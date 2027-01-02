# Metrics and Grafana Dashboards

This document describes the metrics exposed by the proxy and agent components,
how to enable and configure them, and how to use the included Grafana dashboards.

## Enabling Metrics

Metrics are disabled by default. Enable them via CLI flags, environment variables, or config file.

### Proxy

| Method | Example                        |
|--------|--------------------------------|
| CLI    | `--metrics` or `-e`            |
| Env    | `METRICS_ENABLED=true`         |
| Config | `proxy.metrics.enabled = true` |

Default endpoint: `http://proxy-host:8082/metrics`

Port and path are configurable:

```hocon
proxy.metrics {
  enabled = true
  port = 8082
  path = "metrics"
}
```

### Agent

| Method | Example                        |
|--------|--------------------------------|
| CLI    | `--metrics` or `-e`            |
| Env    | `METRICS_ENABLED=true`         |
| Config | `agent.metrics.enabled = true` |

Default endpoint: `http://agent-host:8083/metrics`. Since 4.7.0, the agent can serve its metrics through the proxy
instead, at a path of its own, read in-process, with no port: `agent.metrics.proxyPath`, `--metrics_proxy_path`, or
`METRICS_PROXY_PATH` (see [Prometheus Scrape Configuration](#prometheus-scrape-configuration)).

### JVM Metrics

Both components support optional JVM metrics exports:

```hocon
proxy.metrics {
  standardExportsEnabled = false
  memoryPoolsExportsEnabled = false
  garbageCollectorExportsEnabled = false
  threadExportsEnabled = false
  classLoadingExportsEnabled = false
  versionInfoExportsEnabled = false
  bufferPoolExportsEnabled = false
  compilationExportsEnabled = false
  nativeMemoryExportsEnabled = false
}
```

The same options are available under `agent.metrics`.

The JVM metrics come from the Prometheus Java client 1.x. Since the move to it, the memory metrics put the unit
last (`jvm_memory_used_bytes`, not `jvm_memory_bytes_used`; `jvm_memory_pool_used_bytes`, not
`jvm_memory_pool_bytes_used`; the same for `committed`, `max` and `init`), `jvm_info` is `jvm_runtime_info`, and
`memoryPoolsExportsEnabled` also adds `jvm_memory_pool_allocated_bytes_total`.

Three more groups are off by default:

- `bufferPoolExportsEnabled` adds `jvm_buffer_pool_used_bytes`, `jvm_buffer_pool_capacity_bytes` and
  `jvm_buffer_pool_used_buffers`, by `pool` (`direct` and `mapped`): the memory the JVM's NIO buffer pools hold
  outside the heap.
- `compilationExportsEnabled` adds `jvm_compilation_time_seconds_total`, the time the JIT compiler has spent.
- `nativeMemoryExportsEnabled` adds `jvm_native_memory_reserved_bytes` and `jvm_native_memory_committed_bytes`, by
  `pool`. It reads the JVM's Native Memory Tracking, which is off unless the JVM starts with
  `-XX:NativeMemoryTracking=summary` (for the Docker images, set `JAVA_TOOL_OPTIONS=-XX:NativeMemoryTracking=summary`).
  Without it the flag exports nothing, and tracking adds some overhead of its own.

---

## Proxy Metrics

### Counters

| Metric                                    | Labels    | Description                                                         |
|-------------------------------------------|-----------|---------------------------------------------------------------------|
| `proxy_scrape_requests_total`             | `type`    | Scrape request outcomes. See label values below.                    |
| `proxy_connect_count_total`               | —         | Agent connects the proxy accepted                                   |
| `proxy_agent_connect_refusals_total`      | `reason`  | Agent connects refused: `identity_limit`, `transport_filter_mismatch`, `shared_connection` |
| `proxy_agent_disconnects_total`           | `reason`  | Agents the proxy removed: `eviction`, `termination`, `stream_terminated`, `replaced` |
| `proxy_eviction_count_total`              | —         | Stale agent evictions                                               |
| `proxy_heartbeat_count_total`             | —         | Heartbeats the proxy accepted                                       |
| `proxy_agent_auth_failures_total`         | `reason`  | Agent calls refused for their token: `missing_token`, `unknown_token` |
| `proxy_path_rejections_total`             | `cause`   | Path registrations refused, by `PathRejectionCause`, lowercased     |
| `proxy_binding_mismatches_total`          | `rpc`     | Agent calls naming another agent or identity than their connection's |
| `proxy_tls_handshake_failures_total`      | `reason`  | Agent port TLS handshakes that failed, by `HandshakeFailure`: `not_tls`, `refused`, `timeout`, `closed` |
| `proxy_late_scrape_results_total`         | —         | Scrape results that arrived after their scrape had ended            |
| `proxy_chunk_validation_failures_total`   | `stage`   | Chunk integrity failures (`chunk` or `summary`)                     |
| `proxy_chunked_transfers_abandoned_total` | —         | Chunked transfers whose scrape ended before they finished           |
| `proxy_agent_displacement_total`          | —         | Path registrations that displaced another agent                     |
| `proxy_dashboard_logins_total`            | `outcome` | Dashboard logins: `success`, `failure`, `blocked`                   |
| `proxy_dashboard_refusals_total`          | `reason`  | Dashboard requests refused, by `DashboardRefusal`: `origin`, `host` |
| `proxy_agent_screens_refusals_total`      | `reason`  | Relay launches and update streams refused, by `AgentRelayRegistry.Refusal` |

**`proxy_scrape_requests_total` type labels:**

| Value                   | Meaning                                                                      |
|-------------------------|------------------------------------------------------------------------------|
| `success`               | Scrape completed successfully                                                |
| `timed_out`             | Agent did not answer, and the proxy stopped waiting for it (503)             |
| `upstream_timed_out`    | Agent answered, but its fetch exceeded `agent.scrapeTimeoutSecs`, or Prometheus's shorter scrape timeout, or the target answered 408 or 504 |
| `invalid_path`          | No agent has registered the requested path, or none can: one with a `/` in it or at its end |
| `missing_path`          | A request for `/`, as a load balancer makes: no scrape, so success rates leave it out |
| `agent_disconnected`    | Agent disconnected, was evicted, or was displaced before it answered (503)   |
| `agent_backlog_full`    | The proxy's queue for the agent was full (2 × `scrapeRequestBacklogUnhealthySize`), as the agent isn't taking requests |
| `proxy_in_flight_limit` | In-flight scrapes across agents hit `maxInFlightScrapeRequests`              |
| `proxy_identity_in_flight_limit` | In-flight scrapes for one identity's paths hit `maxInFlightScrapeRequestsPerIdentity` |
| `proxy_result_bytes_limit` | The result or its unzipped body didn't fit `maxInFlightResultMBytes` or its share (503) |
| `client_cancelled`      | Prometheus hung up before the agent answered                                 |
| `missing_results`       | Internal error: results object was null                                      |
| `path_not_found`        | The agent doesn't serve the path, or the target answered 404                 |
| `upstream_error`        | Any other non-2xx from the target, or an unreachable target (503)            |
| `invalid_response`      | Agent answered, but the proxy can't use the answer: a chunk or summary failed validation, its status can't be served, or, on a consolidated path, it's a web page or cut short (502) |
| `content_too_large`     | Over `agent.http.maxContentLengthMBytes`, or the target answered 413         |
| `payload_too_large`     | Unzipped content exceeded `maxUnzippedContentSizeMBytes`                     |
| `invalid_gzip`          | Gzip decompression failed                                                    |
| `proxy_stopped`         | Proxy is shutting down (503)                                                 |
| `invalid_agent_context` | All agents for the path are in an invalid state                              |
| `internal_error`        | The scrape threw, and the client got a 500                                   |

Several values come in proxy-side / agent-side pairs, and the distinction determines where to look:

- `timed_out` is the proxy giving up on an unresponsive agent; `upstream_timed_out` is the agent
  reporting that the *target* was slow. The proxy gives up just before Prometheus's `scrape_timeout` on a consolidated
  path, a second after it on any other, and after `scrapeRequestTimeoutSecs` (90s) for a client that sends no timeout.
  Under stock config a target that never answers an exclusive path is neither: Prometheus's 10s come before the agent's
  15s, so it hangs up first, and the scrape is a `client_cancelled`. Set `agent.scrapeTimeoutSecs` below the job's
  `scrape_timeout` to see `upstream_timed_out` instead. Either way, fix the slow target or raise both timeouts, rather
  than touching the proxy's.
- `content_too_large` is the agent's own `maxContentLengthMBytes` limit rejecting the target
  response, or the target's own 413; `payload_too_large` is the proxy's unzip limit. Both surface as HTTP 413.
- The target's own non-2xx status passes through, so each agent-side label is the agent's own condition or the
  target's same status: `path_not_found` for 404, `upstream_timed_out` for 408 or 504, `content_too_large` for 413,
  and `upstream_error` for the rest. A target the agent couldn't reach, such as a refused connection, is the agent's
  own 503 `upstream_error`; the agent's `agent_scrape_request_count_total{type="failure"}` tells those apart. When
  the proxy fails a scrape itself it says why: `agent_disconnected` (the agent went away mid-scrape — look at the
  agent's connection, not the target), `proxy_stopped`, or `invalid_response`.

### Histograms

| Metric                                 | Labels             | Buckets  | Description                                                 |
|----------------------------------------|--------------------|----------|-------------------------------------------------------------|
| `proxy_scrape_request_latency_seconds` | `path`, `outcome`  | 5ms–90s  | End-to-end scrape latency from request creation to response |
| `proxy_scrape_queue_wait_seconds`      | —                  | 5ms–90s  | Time from request creation until the agent's stream took it, next to nothing for a busy agent |
| `proxy_scrape_response_bytes`          | `path`, `encoding` | 1KB–10MB | Response payload size after decompression                   |
| `proxy_agent_connection_duration_seconds` | `reason`        | 5s–1w    | How long each agent the proxy removed was connected         |

A path's series are removed when its last registration goes away, whether it is unregistered or its agent disconnects, so a retired path stops appearing on `/metrics`. A scrape still in flight when that happens is not recorded, so it cannot bring the series back.

The `outcome` label takes the `proxy_scrape_requests_total` `type` values above, so latency can be split by result.
The `encoding` label is `gzipped` or `plain`.

Latency buckets: `.005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10, 15, 30, 60, 90` seconds. They reach the proxy's
default `scrapeRequestTimeoutSecs` (90s), so a timed-out scrape lands in a bucket rather than `+Inf`.

Response size buckets: `1KB, 10KB, 100KB, 500KB, 1MB, 5MB, 10MB`.

`proxy_agent_connection_duration_seconds` is observed in `Proxy.releaseRemovedAgent`, where
`proxy_agent_disconnects_total` is counted, with the same `reason`, from the agent's connect to its removal, by the
monotonic clock (`AgentContext.connectedFor`), so a wall clock set back or forward doesn't change it. Its
buckets are `5, 15, 30, 60, 90, 120, 300, 600, 1800, 3600, 14400, 86400, 604800` seconds, up to a week. Each `reason`'s
series starts at zero (`startingAtZero`), so `rate()` sees the first agent to leave, and a quantile of them needs
`>= 0`, which drops the `NaN` of a reason no agent left for.

### Gauges

| Metric                                | Description                                                          |
|---------------------------------------|----------------------------------------------------------------------|
| `proxy_start_time_seconds`            | Proxy start time (Unix epoch), by `launch_id`                        |
| `proxy_build_info`                    | Always 1, by `launch_id` and `version`                               |
| `proxy_agent_map_size`                | Number of connected agents                                           |
| `proxy_path_map_size`                 | Number of registered scrape paths                                    |
| `proxy_scrape_map_size`               | Number of in-flight scrape requests                                  |
| `proxy_chunk_context_map_size`        | Number of in-flight chunked transfers                                |
| `proxy_cumulative_agent_backlog_size` | Scrape requests the agents' streams haven't taken yet, 0 for a busy agent |
| `proxy_dashboard_sessions`            | Dashboard pages open                                                 |
| `proxy_agent_screens_bytes`           | Estimated memory the relayed agent dashboards' states hold, in bytes |
| `proxy_agent_screens_max_bytes`       | `proxy.dashboard.agentScreensMaxMBytes`, in bytes                    |
| `proxy_tls_cert_expiry_timestamp_seconds` | The earliest NotAfter in each TLS collection the proxy was given (Unix epoch), by `material`: `cert`, `trust` |
| `proxy_identity_paths`                | The paths each auth identity's agents serve together, by `identity` (`none` for no auth identity) |
| `proxy_identity_path_bytes`           | Estimated memory the paths of each auth identity's agents hold, in bytes, by `identity` |
| `proxy_path_max_bytes`                | `proxy.internal.maxPathMBytes`, in bytes, as the proxy works it out |
| `proxy_identity_path_max_bytes`       | `proxy.internal.maxPathMBytesPerIdentity`, in bytes, as the proxy works it out |
| `proxy_identity_agents`               | The connected agents of each auth identity, by `identity`            |
| `proxy_agent_paths_max`               | The paths of the agent that serves the most                          |
| `proxy_limit`                         | Each `proxy.internal` limit on what agents hold, by `setting`: `maxPathsPerAgent`, `maxPathsPerIdentity`, `maxAgentsPerIdentity` (0 unless `transportFilterDisabled`); 0 is none |
| `proxy_consolidated_path_agents`      | The agents serving each consolidated path, by `path`                 |
| `proxy_agent_screens_partial`         | Relayed agent dashboards shown in part, by `reason`: `too_large`, `total_full`, `resending` |

All but `proxy_start_time_seconds` and `proxy_build_info` are sampled: each is a `GaugeWithCallback`, built by `MetricBuilders.sampledGauge`,
that reads its value from live data structures on each Prometheus scrape, rather than being set on every state
change. The sizes add up across the proxies in a JVM; `proxy_tls_cert_expiry_timestamp_seconds` gives each
material's soonest instead, from the expiries each proxy read from its TLS material once, as it was built
(`TlsMaterial.expiries`). It has no series for a collection the proxy wasn't given, so none with TLS off.
`proxy_agent_paths_max`, `proxy_limit`, and `proxy_identity_path_max_bytes` give the most of any proxy's.

The path counts come from `ProxyPathManager.pathCountSnapshot()`, a copy of `PathCounts` taken under the path map's
lock, and the consolidated paths' agents from `consolidatedPathAgents()`, the path and count alone, copied under it too,
so a scrape reads neither while a registration changes it. `proxy_identity_agents` groups the announced contexts by
identity (`AgentContextManager.agentCountsByIdentity()`): by `AgentContext.authIdentityName`, which binds a context at
its connect with the transport filter disabled, so it counts from the connect on, as `maxAgentsPerIdentity` does, and
otherwise by `identityName`, the identity it registered as. It reads every context, not the sets
`addAgentContextWithinLimit` keeps, which it fills only with the transport filter disabled. The empty identity, which
agents share with agent auth off, is reported as `none` (`ProxyMetrics.NO_IDENTITY`). `proxy_limit` reports every
setting always, each as the proxy enforces it: `maxAgentsPerIdentity` applies only with `transportFilterDisabled`, so it
is 0, none, unless the transport filter is disabled (`ProxyMetrics.LIMITS`).
`proxy_agent_screens_partial` reads `AgentRelayRegistry.partialCopies` under the registry's lock, as
`proxy_agent_screens_bytes` reads `heldBytes`, and reports every `RelayCopy.Partial` value, lowercased.

---

## Agent Metrics

### Counters

| Metric                             | Labels                        | Description                                                            |
|------------------------------------|-------------------------------|------------------------------------------------------------------------|
| `agent_scrape_request_count_total` | `launch_id`, `type`           | Scrape requests processed by this agent                                |
| `agent_scrape_result_count_total`  | `launch_id`, `type`           | Scrape results sent to proxy                                           |
| `agent_connect_count_total`        | `launch_id`, `type`           | Connection attempts, by outcome                                        |
| `agent_disconnects_total`          | `launch_id`                   | Registered connections that ended                                      |
| `agent_endpoint_advances_total`    | `launch_id`                   | Moves to the next proxy endpoint after a failed connect or a rejected registration |
| `agent_heartbeats_total`           | `launch_id`, `outcome`        | Heartbeats sent: `success`, `evicted`, `transient_failure`             |
| `agent_path_rejections_total`      | `launch_id`, `cause`          | Path registrations the proxy refused, by cause                         |
| `agent_discovery_reconciles_total` | `launch_id`, `outcome`        | Path discovery reconciles: `success`, `failure`                        |
| `agent_scrape_retries_total`       | `launch_id`                   | Retries of a target's request                                          |
| `agent_filter_fail_open_total`     | `launch_id`, `path`, `reason` | Scrapes a filter passed through unfiltered: `non_text` (neither text nor protobuf) |
| `agent_dashboard_logins_total`     | `launch_id`, `outcome`        | The agent dashboard's logins: `success`, `failure`, `blocked`          |
| `agent_dashboard_refusals_total`   | `launch_id`, `reason`         | The agent dashboard's requests refused: `origin`, `host`               |
| `agent_filter_lines_dropped_total` | `launch_id`, `path`           | Lines the path's metric filter removed from text; protobuf has none    |
| `agent_filter_bytes_saved_total`   | `launch_id`, `path`           | Bytes saved before gzip by the metric filter                           |
| `agent_dashboard_scrapes_total`    | `launch_id`                   | Scrapes the proxy's dashboard asked for                                |
| `agent_path_takeovers_total`       | `launch_id`                   | Paths the proxy said another agent took over                           |
| `agent_dashboard_relay_failures_total` | `launch_id`               | Dashboard relay failures, each retried while connected                 |

**`agent_scrape_request_count_total` type labels:** `success`, `unsuccessful` (the target answered with a non-2xx
status or a response over `agent.http.maxContentLengthMBytes`), `timed_out` (the scrape ran out of time, its wait for a
turn included), `failure` (the fetch failed without an answer, such as a refused connection or a DNS failure),
`invalid_path` (the proxy asked for a path this agent doesn't serve)

**`agent_scrape_result_count_total` type labels:** `non-gzipped`, `gzipped`, `chunked`, `dropped` (a result lost
because the connection to the proxy closed before it was sent)

**`agent_connect_count_total` type labels:** `success` (the proxy registered the agent), `rejected` (the proxy
refused the registration), `failure` (the connect or the registration failed)

The `agent_scrape_*` counters and latency histogram count only Prometheus's scrapes. A scrape the proxy's dashboard
asked for (its scrape-now), which the proxy marks with the scrape request's `dashboard_scrape` field, counts in
`agent_dashboard_scrapes_total` instead, whatever its outcome: the person who asked sees that, and the proxy's
activity feed records it. An agent that predates the field counts a dashboard scrape as Prometheus's.

The `launch_id` label identifies each agent instance: an agent gets a new one each time it starts, and each of
several agents embedded in one JVM has its own, so you can tell their series apart.

The three `agent_filter_*` counters only create series for paths that have a metric filter configured
(`agent.filters`), so they are absent entirely unless metric filtering is in use.

`agent_path_takeovers_total` is counted in `AgentPathManager.noteTakeover`, once for each takeover the log reports at
WARN, a freed path another agent got first included, so a notice naming the same holder again isn't counted.
`agent_dashboard_relay_failures_total` is counted in `AgentRelay.run` for each failure it retries, the repeats it logs
at DEBUG included, but not for streams that ended, or that ended with the connection; it starts at zero only for an
agent with `agent.dashboard.showOnProxy` on.

### Histograms

| Metric                                 | Labels                    | Buckets | Description                                    |
|----------------------------------------|---------------------------|---------|------------------------------------------------|
| `agent_scrape_request_latency_seconds` | `launch_id`, `agent_name` | 5ms–90s | Time to fetch metrics from the target endpoint |
| `agent_scrape_queue_wait_seconds`      | `launch_id`               | 5ms–90s | Time a request waited for one of `agent.http.maxConcurrentClients` |

Same bucket boundaries as the proxy latency histogram.

### Gauges

| Metric                      | Labels      | Description                                  |
|-----------------------------|-------------|----------------------------------------------|
| `agent_start_time_seconds`  | `launch_id` | Agent start time (Unix epoch)                |
| `agent_build_info`          | `launch_id`, `agent_name`, `version` | Always 1                    |
| `agent_connected`           | `launch_id` | 1 while connected and registered, else 0     |
| `agent_proxy_endpoint_index` | `launch_id` | Endpoint in use, by its place in `agent.proxy.endpoints`; 0 is the primary |
| `agent_paths`               | `launch_id`, `source` | Paths registered with the proxy: `static`, `discovered` |
| `agent_discovery_last_success_timestamp_seconds` | `launch_id` | Discovery's last successful reconcile (Unix epoch) |
| `agent_dashboard_sessions`  | `launch_id` | The agent dashboard's open pages             |
| `agent_scrape_backlog_size` | `launch_id` | Scrape requests waiting for one of `maxConcurrentClients`; a running scrape isn't counted |
| `agent_client_cache_size`   | `launch_id` | Number of cached HTTP clients                |
| `agent_tls_cert_expiry_timestamp_seconds` | `launch_id`, `material` | The earliest NotAfter in each TLS collection the agent was given (Unix epoch): `trust`, `cert` |
| `agent_paths_waiting`       | `launch_id`, `reason` | Paths not registered with the proxy: `taken_over`, `retrying` |
| `agent_discovery_skipped_entries` | `launch_id` | Discovery file entries the last read skipped as unusable, with discovery on |
| `agent_dashboard_relay_up`  | `launch_id` | 1 while the dashboard relay's streams are open, else 0; only while connected to a proxy that granted it |
| `agent_stuck_sources`       | `launch_id` | In-process sources with a call that outlived its scrape's timeout; only with a source |

`agent_paths_waiting` reads `AgentPathManager.takenOverContexts` for `taken_over`, which also has the paths the proxy
refused and then said were free, until the agent gets them, and for `retrying` its `retryingPathCount`, the failures in
`pathFailures` marked retrying whose path is neither registered nor taken over: a static path the retry task tries
again, or a discovered one the next reconcile does, as the agent's dashboard shows them. Both read the manager's
concurrent maps, never under `pathMutex`, which a reconcile holds across its calls to the proxy.
`agent_discovery_skipped_entries` reads `PathDiscoveryService.skippedEntries`, `agent_stuck_sources`
`AgentHttpService.stuckSourceCount`, and `agent_dashboard_relay_up` `AgentRelay.isUp`, which is true from the start of
each attempt to its end. The relay gauge reports only while `isConnectedToProxy` and the registration's
`dashboard_relay` (`proxyWantsRelay`) hold, so an agent whose proxy has agent screens off has no relay series, where
a 0 would read as a relay that's down.

---

## Design Rationale

### Why Histograms Instead of Summaries

Latency metrics use histograms rather than summaries for two reasons:

1. **Aggregation** — `histogram_quantile()` can aggregate across multiple proxy
   or agent instances. Summary quantiles cannot be meaningfully aggregated.
2. **Per-path breakdown** — the `path` label on the proxy histogram lets you
   identify slow scrape targets. This is safe because paths are bounded by
   explicit agent registration (not arbitrary request input).

### Metric Placement

Metrics are incremented at specific points in the request lifecycle:

```
Prometheus ─── HTTP GET ──→ Proxy                        Agent
                             │                             │
                 records the request's start time          │
                             │                             │
                 scrapeQueueWait.observe(age)              │
                 writeScrapeRequest() ── gRPC stream ──→ fetchScrapeUrl()
                             │                     agentLatency.startTimer()
                             │                             │
                             │                     HTTP GET to target
                             │                             │
                             │                     agentLatency.observeDuration()
                             │                     scrapeRequestCount.labelValues(type).inc()
                             │                     scrapeResultCount.labelValues(type).inc()
                             │                             │
                 assignScrapeResults() ←── gRPC ───────────┘
                             │
                 scrapeResponseBytes.observe()
                 scrapeRequestLatency.observe(elapsed)
                 scrapeRequestCount.labelValues(outcome).inc()
                             │
               ←── HTTP response ───
```

### Chunk Metrics

A response whose gzipped body reaches `chunkContentSizeKbs` (default 32 KB) is split into chunks with CRC32
checksums. Two metrics track integrity issues:

- `proxy_chunk_validation_failures_total` — incremented when a chunk or summary
  fails CRC validation. Label `stage` is `chunk` (mid-transfer) or `summary`
  (final validation). These indicate network corruption or agent bugs.
- `proxy_chunked_transfers_abandoned_total` — incremented when a transfer ends
  unfinished: its agent disconnects or is evicted, its stream ends before the
  summary, or its scrape ends first (Prometheus's or the proxy's timeout, or
  Prometheus hanging up). Once per transfer, whichever of the agent's removal,
  the stream's end, the scrape's handler, or the transfer's next message
  removes it.

### Agent Displacement

When a non-consolidated agent registers a path already owned by another agent,
the previous agent is displaced. `proxy_agent_displacement_total` tracks these
events. A displaced agent of another launch stays connected without the path, so
two agents claiming the same exclusive path settle with the later one serving it,
and the counter rises once per path rather than on every reconnect; a redeploy or
a deliberate failover looks the same. The proxy logs, at INFO, each agent left
connected without paths and the agent that took them, and tells the displaced
agent, which takes the path back once no agent serves it; each refused attempt
counts in `proxy_path_rejections_total` as `held_by_another_agent`. A live agent's path is
displaced only by an agent of the same auth identity, as in a redeploy; another
identity's registration is rejected and logged at WARN instead.

---

## Grafana Dashboards

Two dashboards are included in `grafana/`:

| File                     | Dashboard         | Purpose                                          |
|--------------------------|-------------------|--------------------------------------------------|
| `prometheus-proxy.json`  | Prometheus Proxy  | Proxy health, throughput, latency, errors        |
| `prometheus-agents.json` | Prometheus Agents | Agent health, scrape activity, per-agent latency |

`grafana/alerts.yml` holds Prometheus alerting rules for the same metrics: success rate, P99 latency, connected
agents, agents' backlogs, oversized payloads, evictions, refused agent tokens and paths, an identity's paths or agents
or the busiest agent's paths past 80% of their limit, agent connect failures and disconnects, failing discovery, an
agent off its primary proxy, a proxy's or an agent's TLS certificate within 14 days of expiring, an agent's path waiting
to register for 10 minutes, a discovery file with entries the agent skips, and the proxy itself being down.
Add it to Prometheus' `rule_files` and tune the thresholds; `make check-rules` validates it with `promtool` and runs its
unit tests, `etc/promtool/alerts-test.yml`. Its rules are for proxies that each have agents: two of them fire all the
time for a high-availability pair, whose forms of the two, in `src/test/kotlin/website/HaPairAlerts.yml`, the website's
Running in Production page shows, and `make check-rules` tests with `etc/promtool/ha-pair-alerts-test.yml`.

### Requirements

- Grafana 10.0 or later
- A Prometheus datasource scraping the proxy's and the agents' metrics endpoints, with each agent in its own job (see
  [Prometheus Scrape Configuration](#prometheus-scrape-configuration))

### Import

1. In Grafana, go to **Dashboards > Import**
2. Upload the JSON file or paste its contents
3. Open the dashboard and pick your Prometheus datasource in its **Datasource** drop-down; it starts on Grafana's
   default datasource

### Dashboard Variables

Both dashboards use template variables:

| Variable     | Dashboard | Purpose                                                                                  |
|--------------|-----------|------------------------------------------------------------------------------------------|
| `datasource` | Both      | Prometheus datasource selector                                                           |
| `job`        | Proxy     | The job or jobs the proxy's metrics are scraped under                                    |
| `instance`   | Proxy     | One proxy, when a job scrapes more than one (a high-availability pair)                   |
| `path`       | Proxy     | The paths shown in the Per-Path P99 Latency panel                                        |
| `agent`      | Agents    | The agents shown, by job: every agent panel keys on `job`, so scrape each in its own job |

### Proxy Dashboard Panels

| Section             | Panels                                                                | What to Watch                                                                                             |
|---------------------|-----------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------|
| **Overview**        | Uptime, Connected Agents, Registered Paths, Success Rate, Error Count, Version, TLS certificate expires in | Success rate dropping below 99% or error count spiking; a TLS certificate under 30 days from expiring |
| **Throughput**      | Requests/sec by outcome (stacked), Success vs Error rate              | Sudden changes in request volume or error ratio                                                           |
| **Latency**         | P50/P90/P99 percentiles, Queue wait P50/P90/P99, Per-path P99         | P99 creeping up indicates a slow target, a network issue, or a busy agent, whose queue wait is on the agents dashboard |
| **Payload**         | Response size percentiles, Encoding distribution                      | Unexpectedly large responses; shift between gzip and plain                                                |
| **Internal State**  | Backlog, Scrape map, Chunk context map, Heartbeat rate                | A backlog that lasts means an agent isn't taking requests, not that it's busy; agents heartbeat only when idle, so zero is normal under load |
| **Paths & Limits**  | Identity paths, identity agents, and the busiest agent's paths as a share of their limits, Consolidated paths below two agents | A share nearing 80%, where the alerts warn; a consolidated path down to one agent |
| **Errors & Events** | Error breakdown by type, Agent disconnects by reason, Connection age P50/P90 by reason, Connects/refusals/displacements, Late results | Which error types dominate; frequent evictions indicate connectivity problems; connections that end young |
| **Security & Rejections** | Auth failures by reason, Path rejections by cause, Binding mismatches by RPC, TLS handshake failures by reason, Dashboard refusals by header, Relayed dashboard refusals by reason | An agent with a bad token, or a path that keeps being refused; a plaintext or untrusted client on a TLS agent port; a reverse proxy or page the dashboard's settings don't name |
| **Chunk Health**    | Chunk validation failures, Abandoned transfers                        | Any non-zero value warrants investigation                                                                 |
| **Dashboard**       | Logins by outcome, Open pages, Relayed agent dashboard memory, Agent screens held in part | Wrong or blocked logins; held memory staying at its limit; agents' dashboards shown in part |

### Agents Dashboard Panels

| Section             | Panels                                                             | What to Watch                                                                                                                 |
|---------------------|--------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------|
| **Overview**        | Agent count, Connected, Not on primary, Total scrape rate, TLS certificate expires in, Uptime, Versions, and TLS certificate expiry tables | Unexpected agent count changes; an agent not connected, or on a backup endpoint; a TLS certificate under 30 days from expiring, and the agent it's in |
| **Connections**     | Successful connections, failures and rejections, Connected by agent, Disconnects and endpoint advances, Heartbeats by outcome | Failure spikes indicate proxy or network issues; a rejected connect is the proxy refusing the agent; an agent scraped through the proxy can't be read while it can't connect, so watch its job's `up` |
| **Scrape Activity** | Request rate by agent, Unsuccessful scrapes by agent, Result types, Retries, Filter fail-open, Stuck in-process sources | Imbalanced load; unsuccessful scrapes point at a failing target; any `dropped` result is a scrape lost to a closed connection; a stuck source fails its scrapes |
| **Paths & Discovery** | Registered paths by source, Waiting paths by reason, Takeovers, Path rejections by cause, Discovery reconciles, Since last discovery, Skipped discovery entries | A path the proxy keeps refusing, or another agent took over; a discovery file that fails to read, or has entries the agent skips |
| **Latency**         | P50/P90/P99 overall, Queue wait P50/P90/P99, P99 per agent         | Per-agent latency outliers point to slow targets; queue wait climbing means too few `agent.http.maxConcurrentClients`              |
| **Agent Internals** | Backlog size, HTTP client cache size                               | Growing backlog means the agent is falling behind                                                                             |
| **Dashboard**       | Logins by outcome, Refusals by header, Open pages, Dashboard relay | Wrong or blocked logins to an agent's dashboard, and requests refused for their Origin or Host; a relay to the proxy's screens page that's down or failing |

---

## Prometheus Scrape Configuration

The proxy runs next to Prometheus, so Prometheus scrapes its metrics port directly. The agents sit behind firewalls,
so Prometheus scrapes each agent's metrics through the proxy, at a path of the agent's own. Since 4.7.0, the agent
serves them at that path itself, read in-process, with no metrics port to open:

```hocon
agent {
  metrics.proxyPath = cluster_a_agent_metrics
}
```

Or the agent turns on its metrics port and scrapes it through a path of its own, as it did before 4.7.0:

```hocon
agent {
  metrics.enabled = true
  pathConfigs: [
    # ... the agent's targets, plus its own metrics, from its own port:
    { name: "Agent metrics", path: cluster_a_agent_metrics, url: "http://localhost:8083/metrics" }
  ]
}
```

```yaml
scrape_configs:
  - job_name: 'prometheus-proxy'
    static_configs:
      - targets: [ 'proxy-host:8082' ]

  # One job per agent, each scraping that agent's metrics path through the proxy
  - job_name: 'agent-cluster-a'
    metrics_path: /cluster_a_agent_metrics
    static_configs:
      - targets: [ 'proxy-host:8080' ]
```

Give each agent its own job: the Agents dashboard tells agents apart by `job`. `grafana/alerts.yml`'s `ProxyDown` rule
expects the proxy's job to be named `prometheus-proxy`. Adjust hostnames and ports to match your deployment.

---

## Useful PromQL Queries

**Scrape success rate (last 5 minutes), without requests for `/`, which aren't scrapes:**

```promql
(sum(rate(proxy_scrape_requests_total{type="success"}[5m])) or vector(0))
  / sum(rate(proxy_scrape_requests_total{type!="missing_path"}[5m])) * 100
```

**P99 scrape latency:**

```promql
histogram_quantile(0.99,
  sum by (le) (rate(proxy_scrape_request_latency_seconds_bucket[5m]))
)
```

**P99 latency per path:**

```promql
histogram_quantile(0.99,
  sum by (le, path) (rate(proxy_scrape_request_latency_seconds_bucket[5m]))
)
```

**Median response size:**

```promql
histogram_quantile(0.5,
  sum by (le) (rate(proxy_scrape_response_bytes_bucket[5m]))
)
```

**Error rate by type:**

```promql
sum by (type) (rate(proxy_scrape_requests_total{type!~"success|missing_path"}[5m]))
```

**Agent scrape latency by agent name:**

```promql
histogram_quantile(0.99,
  sum by (le, agent_name) (rate(agent_scrape_request_latency_seconds_bucket[5m]))
)
```

**Proxy uptime:**

```promql
time() - proxy_start_time_seconds
```

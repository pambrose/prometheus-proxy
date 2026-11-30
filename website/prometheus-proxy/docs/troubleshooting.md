---
icon: lucide/life-buoy
---

# Troubleshooting

A symptom-driven guide to the failures Prometheus Proxy most commonly produces, with how to confirm each cause and how
to fix it.

!!! tip "Try the dashboards first"

    The proxy's [dashboard](web-dashboard.md) shows the connected agents, the paths each one serves, and their recent
    scrapes on one screen, and can scrape a path on demand, which answers most of the questions below without reading
    logs. It's off by default: the proxy's `--dashboard` turns it on. Anyone who can reach its port can read it until
    you set a login, so read [Exposure](dashboard-exposure.md#exposure) first.

    It shows only what reaches the proxy, so an agent that can't connect never appears there. The agent's own
    [dashboard](agent-dashboard.md), which the agent's `--dashboard` turns on, shows that side: the last error from
    each proxy endpoint, and each path the proxy refused, with its reason.

## First Steps

Before looking up a specific symptom, gather what the proxy and the agent can tell you:

1. **Enable admin and metrics endpoints** on both proxy and agent (`--admin --metrics`, or
   `ADMIN_ENABLED=true METRICS_ENABLED=true`). See [Monitoring](monitoring.md).
2. **Check that each is up and healthy**: `curl http://<host>:<admin-port>/ping` answers `pong`, and
   `curl http://<host>:<admin-port>/healthcheck` answers with the health checks' JSON. The admin port is `8092` on the
   proxy and `8093` on the agent by default.
3. **Scrape the path directly**, bypassing Prometheus, with `curl -i http://<proxy-host>:8080/<path>`. The HTTP
   status narrows down the cause; [Prometheus Scrape Returns an Error](#prometheus-scrape-returns-an-error) covers
   each one.
4. **Watch the outcome metric**: `proxy_scrape_requests_total` is labeled by `type`
   (`success`, `timed_out`, `upstream_timed_out`, `agent_disconnected`, `path_not_found`, `upstream_error`,
   `content_too_large`, `payload_too_large`, …). Whichever `type` is incrementing names the failure
   mode; see [Monitoring](monitoring.md) for the full table.
5. **Read the logs.** The proxy and the agent log the reason for most rejections, at WARN or INFO.

## The Proxy or Agent Exits at Startup

### `java.net.BindException: Address already in use`

Another process already listens on one of the proxy's ports: the HTTP port Prometheus scrapes (default `8080`),
the agent gRPC port (`50051`), or, when they're enabled, the admin (`8092`), metrics (`8082`), or dashboard
(`8094`) port. The proxy logs the exception and exits with status 1, so a supervisor's restart policy retries it;
before 4.3.0 it kept running instead. An agent does the same when its admin (`8093`), metrics (`8083`), or dashboard
(`8095`) port is taken, and an [embedded agent](embedded-api.md#agentstartasyncagent) throws an
`IllegalStateException` with the `BindException` as its cause, having released the ports it had opened.

- Find what holds the port: `lsof -nP -iTCP:8080 -sTCP:LISTEN` (macOS, Linux) or `ss -ltnp 'sport = :8080'`
  (Linux).
- Stop that process, or move the proxy to a free port with the matching option in the
  [CLI Reference](cli-reference.md).

### `Invalid configuration: …`

A setting failed a check at startup. The line names the setting and why it was refused: fix it and start again. A
standalone proxy or agent logs this one line and exits with status 1; before 4.5.0, some of these settings ended in
an uncaught exception's stack trace instead. An [embedded agent](embedded-api.md#agentstartasyncagent) throws a
`ConfigLoadException` with the same reason. When the setting came from the app's environment through
[`fromEnvironment()`](embedded-agent.md#settings-from-the-environment), the line names the variable too, as in
`Invalid configuration: PROMETHEUS_PROXY_CERT, read by fromEnvironment() for agent.tls.trustCertCollectionPem:
trustCertCollectionPem is neither PEM text nor the base64 of PEM text`: fix the variable.

Settings that fail startup since 4.5.0:

- `proxy.http.idleTimeoutSecs` of `0`, or a negative value other than `-1`. `0` never turned the timeout off; `-1`
  gives the default, 45 seconds ([Proxy Configuration](configuration/proxy.md)).
- A service discovery `targetPrefix` with a query or fragment ([Prometheus Service Discovery](service-discovery.md)).
- A `proxy.auth` identity named `legacy-agent-token`, the name the legacy shared token has
  ([Security](security/index.md)).
- An agent `pathConfigs` path with whitespace, a control character, `?`, or `#`, which no scrape can reach.
- A `proxy.dashboard.links` entry the dashboard can't use, or an `icon` it doesn't have
  ([Links](web-dashboard.md#links)).
- A negative `proxy.internal.maxTargetUrlLength` or `proxy.internal.maxAgentsPerIdentity`, and since 4.7.0 a negative
  `proxy.internal.maxPathsPerIdentity` or `proxy.internal.maxLabelsPerPath`.
- Since 4.8.0, a `proxy.auth` path pattern with a `/` after its leading one, such as `team_a/*`, which no path can
  match ([Security](security/index.md#per-agent-identities-and-path-authorization)), and, with service discovery on, a
  `proxy.service.discovery.path` of whitespace, `/` alone, or more than one leading slash
  ([Prometheus Service Discovery](service-discovery.md)).
- Since 4.8.0, an agent proxy endpoint with no host, such as `:50051` or `[]`, or with anything but `:port` after a
  bracketed IPv6 address, such as `[::1]50051`, and a TLS certificate, key, or trust collection file the proxy or
  agent can't read, which ended in a stack trace before.
- Since 4.8.0, an agent `pathConfigs` path or `agent.metrics.proxyPath` of more than one segment, such as
  `app/metrics` or `//metrics`, which no scrape can reach ([Path Rules](configuration/agent.md#path-rules)).
- Since 4.8.0, a `proxy.dashboard.screens` entry the screens page can't use: a name that's blank, has no letter or
  digit, or is longer than 64 characters, two names with the same id, a name whose id is `proxy` or `all`, a `url`
  that's empty, as an unset variable leaves it, that isn't an absolute `http` or `https` URL, or that carries a
  username or password, or a `start` that doesn't begin with `/` or `?`; more than 32 screens; and, with screens
  listed, a `proxy.dashboard.path` of `/screens` ([Screens Page](screens-page.md#screens)).

## Agent Can't Connect to the Proxy

An agent that can't connect never appears on the proxy's dashboard. Its own dashboard's
[Connection view](agent-dashboard.md#the-connection-view) shows each proxy endpoint, in failover order, with the last
error the agent got connecting to it, so a proxy that's down, a wrong port, a refused token, and a TLS mismatch each
show there, not only in the agent's log. Turn it on with the agent's `--dashboard` and open it on the agent's port,
`8095` by default: the proxy's [screens page](screens-page.md#agent-screens) shows an agent's dashboard only through
the connection that's failing.

### Connection Refused / Timeouts on the gRPC Port

- Check that the agent's proxy address (`--proxy`, `PROXY_HOSTNAME`, or `agent.proxy.hostname`, with a port when it
  isn't the default `50051`) reaches the proxy from the agent's host. In Kubernetes, that's usually a `LoadBalancer`
  Service's host; see [Kubernetes](kubernetes.md#exposing-grpc-to-remote-agents).
- Check that a firewall or security group lets the agent connect out to the proxy's gRPC port.
- gRPC runs over HTTP/2, so an L7 reverse proxy, load balancer, or ingress in front of the proxy must speak HTTP/2 and
  gRPC.

### `UNAUTHENTICATED: Missing or invalid agent token`

The proxy has an agent token configured and the agent's token is missing or doesn't match.

- **Where it shows:** since 4.7.0, the agent logs it at ERROR, without a stack trace, as
  `The proxy at <host:port> refused the agent's token (...)`, or, with no token,
  `The proxy at <host:port> requires an agent token, and the agent sends none (...)`, followed by where the token is
  set. It logs it on its first attempt, again every 10 minutes while it lasts, and again once it has connected in
  between, as after a failover; its reconnects every few seconds are at DEBUG. It keeps retrying, since a token
  changed on the proxy can make the rejection go away. The proxy logs
  `Refused an agent from <host> (UNAUTHENTICATED): it sent an unknown agent token` (or `no agent token`) at WARN, at
  most once a minute for each host.

- **Fix:** set the **same** `--agent_token` / `AGENT_TOKEN` on the agent as on the proxy, or, with
  [per-agent identities](security/index.md#per-agent-identities-and-path-authorization), the token of the agent's
  `proxy.auth` identity. An [embedded agent](embedded-agent.md)'s is its builder's `token()`, which
  `fromEnvironment()` reads from `PROMETHEUS_AGENT_TOKEN`; the agent's own `AGENT_TOKEN`, if the app's environment has
  one, takes precedence over it. An empty token on the proxy disables the check only when no `proxy.auth` identities
  are configured. See [Security](security/index.md#agent-authentication-pre-shared-token).

## Prometheus Scrape Returns an Error

Scrape the path directly with `curl -i` and match the status. A non-2xx status the target answers with passes
through to Prometheus. Its label in `proxy_scrape_requests_total` is `path_not_found` for a 404, `upstream_timed_out`
for a 408 or 504, `content_too_large` for a 413, and `upstream_error` for any other; the agent's own 404, timeout,
and size limit carry the same labels.

### `404 Not Found`

The proxy has no usable mapping for that path, or the target answered 404.

- **`metrics_path` mismatch** (`invalid_path`): Prometheus's `metrics_path` must equal the agent's `path` exactly,
  with a single leading slash: a `path` of `app1_metrics` in the agent is `metrics_path: '/app1_metrics'` in
  Prometheus.
- **Multi-segment path**: a registered `path` containing an embedded `/` is rejected at
  registration with `Multi-segment path not supported (use a single path segment)`, and
  scrapes 404. Use a single segment, such as `app_metrics`, not `app/metrics`. The agent refuses
  such a path itself, as it does one with a second leading slash (`//app_metrics`): a
  `pathConfigs` entry at startup, and a discovery entry when it reads the file.
- **Agent not registered** (`invalid_path`): confirm the agent started cleanly and registered the path, with
  `proxy_path_map_size` and the agent's log.
- **Agent gone** (`invalid_agent_context`): every agent on the path has disconnected, and the
  path is on its way out, which shows only briefly, as the path's last agent leaves. Check
  `proxy_agent_map_size` and whether the agent is up.
- **Target answered 404** (`path_not_found`): the agent reached the target, but the path's `url` names a page the
  target doesn't serve. Check the `url` in the agent's config.

### `503 Service Unavailable`

The path is known but cannot be served right now, or the agent couldn't reach the target.

- **Proxy shutting down** (`proxy_stopped`): the proxy is stopping, and answers no more scrapes.
- **Agent disconnected** (`agent_disconnected`): the path's agent left before or during the scrape, whether it
  disconnected, was evicted, or lost the path to another agent. It's expected, and brief, while an agent restarts.
  Consolidated mode keeps a path answering while one of its agents is down, when each agent scrapes its own instance
  of the service; see [Consolidated Mode](advanced.md#consolidated-mode).
- **Agent didn't answer in time** (`timed_out`): the proxy waited `proxy.internal.scrapeRequestTimeoutSecs` (90s)
  for the agent; see [408 Request Timeout and Other Timeouts](#scrape-hangs-then-times-out).
- **Agent or proxy busy** (`agent_backlog_full`, `proxy_in_flight_limit`): the agent's queue already holds twice
  `proxy.internal.scrapeRequestBacklogUnhealthySize` scrapes, or `proxy.internal.maxInFlightScrapeRequests` scrapes
  are in flight across all agents. See [Performance Tuning](advanced.md#performance-tuning).
- **Target unreachable** (`upstream_error`): the agent couldn't connect to the target, as when it is down or its name
  doesn't resolve, and answered 503 itself. The agent counts these in
  `agent_scrape_request_count_total{type="failure"}`, and a 503 the target answered with as `unsuccessful`.

### `502 Bad Gateway`

- **Target error** (`upstream_error`): the target itself answered 502; check the target.
- **Unusable response** (`invalid_response`): the agent answered, but a chunk or summary failed
  validation, or it reported a status the proxy can't serve: one outside 200–599, or a 204, 205, or 304, which can't
  carry the body the proxy always sends. Check `proxy_chunk_validation_failures_total` and the proxy log, which names
  the status.
- **Zipped payload too large** (`invalid_response`): a result sent in chunks passed
  `proxy.internal.maxZippedContentSizeMBytes` (default `5`) before it was unzipped, and the proxy log says `Zipped
  content size … exceeds maximum allowed size`. Raise the limit for a target with that much to send.

### `413 Payload Too Large`

The scrape body exceeded a configured size limit.

- **Agent side:** raise `agent.http.maxContentLengthMBytes` (default `10`). Outcome label
  `content_too_large`.
- **Proxy side:** raise `proxy.internal.maxUnzippedContentSizeMBytes`, the limit on a result's size once it's
  unzipped, which holds a body the agent sent without gzip too; `0` rejects every result. Outcome label
  `payload_too_large`.
- The two limits are independent, and both answer with a 413: the outcome label tells you which one rejected the
  scrape.

### `408 Request Timeout` and Other Timeouts { #scrape-hangs-then-times-out }

A scrape that hangs ends at one of two timeouts, and its status says which. Because the agent's `scrapeTimeoutSecs`
(15s) is well below the proxy's `scrapeRequestTimeoutSecs` (90s), a slow target normally ends at the agent's, as a 408.

- <span class="pp-status pp-status--crit">408 Request Timeout</span> (`upstream_timed_out`): the agent answered in
  time, to report that its fetch of the *target* ran out of time: the target is slow, or the agent's connection to it
  never completed. A 408 or 504 the target answers itself passes through, with the same label. Fix the target, or
  raise the agent's `scrapeTimeoutSecs` (default `15`), its `clientTimeoutSecs` (default `90`), or both. The agent
  also stops at Prometheus's own `scrape_timeout`, which the proxy forwards in `X-Prometheus-Scrape-Timeout-Seconds`,
  so raise that too. The agent passes the timeout it enforces on to the target in the same header, so exporters that
  size their work by it, such as blackbox_exporter, finish within it.
- <span class="pp-status pp-status--crit">503 Service Unavailable</span> (`timed_out`): the agent never answered the
  proxy at all, because it's unresponsive or the link to it is broken. Check the agent is still connected
  (`proxy_agent_map_size`), and raise `proxy.internal.scrapeRequestTimeoutSecs` only if the agent legitimately needs
  longer than 90s.
- Either can mean the agent is saturated: raise `agent.http.maxConcurrentClients` (default `1`) so scrapes run in
  parallel, and watch `agent_scrape_backlog_size` and `proxy_cumulative_agent_backlog_size`. See
  [Performance Tuning](advanced.md#performance-tuning).

## Registration Is Rejected

The proxy logs the reason and returns `valid = false` to the agent:

| Log reason                                                  | Cause / fix                                                                 |
|:------------------------------------------------------------|:----------------------------------------------------------------------------|
| `Multi-segment path not supported (use a single path segment)` | The `path` contains an embedded `/`. Use one segment.                    |
| `Invalid path: /… ('…' can't appear in a scrape's request path)` | The `path` contains whitespace, a control character, `?`, or `#`, which no scrape can reach. Rename it. |
| `Consolidated agent rejected for non-consolidated path`     | A consolidated agent tried to join a path another agent owns non-consolidated. Make **all** agents for the path consolidated, or none. |
| `Non-consolidated agent rejected for consolidated path`     | A non-consolidated agent tried to join a consolidated path. Make **all** agents for the path consolidated, or none. |
| `Agent identity '…' denied registration of path /…` (the agent logs `… is not authorized to register path /…`) | The path matches none of the `paths` patterns of the agent's [`proxy.auth` identity](security/index.md#per-agent-identities-and-path-authorization). Add a pattern that covers it, or rename the path. |
| `Path /… is served by identity '…'; identity '…' cannot take it over` (or `join it`) | A live agent of another identity serves the path. The agent retries, and registers the path once that agent is gone. To move the path, stop the old agent; for both to serve it, give them the same identity and consolidated mode. |
| `Path /… is served by agentId … (…), of another launch; agentId … takes it back once that agent leaves` (INFO) | Not a fault. Another agent took the path over, and this one, told so, is waiting to take it back; see [An agent is connected but serves no paths](#an-agent-is-connected-but-serves-no-paths). |
| `Path /… is N characters, over proxy.internal.maxPathLength (…)` | Shorten the path, or raise the limit ([Internal Settings](configuration/proxy.md#internal-settings)). |
| `Labels for path /… are N bytes, over proxy.internal.maxLabelsSizeBytes (…)` | Trim the path's `labels`, or raise the limit. |
| `Path /… has N labels, over proxy.internal.maxLabelsPerPath (…)` | Drop some of the path's `labels`, or raise the limit. |
| `Agent … already serves N paths, the proxy.internal.maxPathsPerAgent limit (…); path /… refused` | Spread the paths across more agents, or raise the limit. |
| `The agents of identity '…' already serve N paths, the proxy.internal.maxPathsPerIdentity limit (…); path /… refused` (or `with no auth identity`) | The agents that share the identity hold that many paths together; with agent auth off, or only the legacy `agentToken`, that's every agent. Raise the limit, or split the agents across identities. |
| `Invalid path: /… is the service discovery path, which the proxy serves itself` | The proxy serves that path itself, as it does `favicon.ico` and, when enabled, the [Blitz verification path](service-discovery.md#labels). Rename it. |

See [Consolidated Mode](advanced.md#consolidated-mode) for the all-or-nothing rule. The agent retries the
consolidation and identity conflicts, and a path another agent took over, which clear once the agents serving the path
leave; it doesn't retry the others while it stays connected.

The proxy logs the first rejection of a path for an agent connection at WARN, and an identical repeat at
DEBUG, since an agent retries a rejection that can clear, and a lasting conflict would otherwise fill the log.
A multi-segment path is logged at ERROR, and a path the agent's identity may not register at WARN, each time, as the
agent retries neither. To see every attempt, set `io.prometheus.proxy.ProxyPathManager` to DEBUG. The agent logs its
own side of the same conflict, so its log shows whether it is still retrying.

### An Agent Is Connected but Serves No Paths

Another agent registered the same paths without consolidated mode and took them over: the later registration
serves a path, and the agent it displaced stays connected without it. The proxy logs it at INFO:

``` { .text .pp-output title="The proxy's log" }
agentId 1 keeps its connection without paths after agentId 2, of another launch, took over /orders_metrics; ...
```

The proxy tells the displaced agent, which logs a WARN naming the agent that took the path, and its
[dashboard](agent-dashboard.md) shows the path `retrying`, taken over by that agent. It takes the path back once no
agent serves it, within seconds, without reconnecting, and never while the other agent does, even after its own
connection drops and it reconnects.

If the proxy refuses to give the path back for a cause that can't clear, such as an identity no longer allowed it, the
agent stops waiting for it, and the dashboard shows it `refused`. An agent left with no static path served, none to
retry, and no discovery then reconnects rather than stay connected to a proxy that serves none of its paths; as at any
connect, a proxy that refuses every one of its static paths sends it on to the next in `agent.proxy.endpoints`.

If both agents should serve the paths, set `agent.consolidated = true` on each. If only one should, remove the
paths from the other's config, or stop it. Earlier versions disconnected the displaced agent, so the two took the
paths from each other in turn, each reconnecting every few seconds. Agents and proxies predating the notice show a
taken-over path as registered on the displaced agent, which takes it back only when it reconnects.

## TLS Handshake Failures

- **Untrusted certificate**: the side validating the certificate needs the CA that signed it in its
  `trustCertCollectionFilePath`.
- **Host name not in the certificate**: the certificate's SAN must match the host name the agent dials, or the agent
  must set `tls.overrideAuthority` to a name it does carry, as the test fixtures set `foo.test.google.fr`.
- **Mutual TLS**: the **agent** must also present a certificate and key, with `certChainFilePath` and
  `privateKeyFilePath`, and the proxy must trust the CA that signed it. The proxy rejects an agent configured for
  server-only TLS.
- For HTTPS **scrape targets** signed by a private CA, point the agent at
  `--https_truststore` rather than disabling validation with `--trust_all_x509`.

See [TLS Setup](security/tls.md) and the [example configs](examples.md).

## Metrics or Admin Endpoints Don't Answer

The endpoints are **disabled by default**, so their ports refuse connections until you enable them with
`--admin` / `--metrics` (or `ADMIN_ENABLED=true` / `METRICS_ENABLED=true`). A 404 means the port is up but serves
no such path: scrape `/metrics` on the metrics port (`8082` proxy, `8083` agent), and `/ping`, `/healthcheck`,
`/version`, and `/threaddump` on the admin port (`8092` proxy, `8093` agent).

An agent's metrics at a proxy path (`agent.metrics.proxyPath`, or an embedded agent's `agentMetricsAt(path)`) open no
port: scrape them through the proxy, at `http://<proxy-host>:8080/<path>`, which answers only while the agent is
connected and has registered the path. A 404 there means it hasn't; the agent's startup log names the path, and
[Port or Proxy Path](monitoring.md#port-or-proxy-path) says when the port suits instead.

## Disconnects Aren't Detected behind nginx

With `transportFilterDisabled` (required when fronting gRPC with nginx), the proxy notices an
agent leave when the agent's request stream ends, which a disconnect normally does at once. An
agent that dies before opening that stream, or whose connection stays half-open, stays listed
until [`proxy.internal.maxAgentInactivitySecs`](configuration/proxy.md#internal-settings) (default 60s) evicts it.
This is expected; see
[nginx Reverse Proxy](advanced.md#nginx-reverse-proxy).

### Agents Reconnect Every Minute behind nginx

The agent logs `RST_STREAM closed stream` on `writeChunkedResponsesToProxy()` or `writeResponsesToProxy()`, or
`HTTP status code 504` on `readRequestsFromProxy()` or `readPathNoticesFromProxy()`, then `Disconnected from proxy`,
about a minute after it connects, and again every minute, scraped or not. Its paths are gone from the proxy for a moment
each time, so a scrape can fail.

- **Cause:** nginx closes a gRPC stream that's quiet for 60 seconds, and an agent's stream for chunked results carries
  nothing while its results are small, and its other streams nothing between scrapes. A current agent and proxy keep
  their streams open with keepalives, but only when both support them, so this happens when the agent or the proxy is
  from 4.6.0 or earlier, or when a reverse proxy's idle timeout is under `proxy.internal.streamKeepAliveSecs`.
- **Fix:** upgrade both, or raise `grpc_read_timeout` and `client_body_timeout` to a day or more; under a shorter idle
  timeout, lower `streamKeepAliveSecs` below it. See [nginx Reverse Proxy](advanced.md#nginx-reverse-proxy).

### Agents Reconnect with HTTP Status 413 behind nginx

The agent logs `writeResponsesToProxy(): UNKNOWN HTTP status code 413`, then `Disconnected from proxy`, and reconnects
at once, again and again at an even pace, hours apart for small results, minutes apart for large ones. nginx's error log
says `client intended to send too large chunked body`.

- **Cause:** nginx counts all an agent sends on a stream as one request body, and an agent's streams of scrape results
  stay open while it's connected, so nginx ends one with 413 once its results pass `client_max_body_size`, 1 MB by
  default. Every agent is affected, whatever its version.
- **Fix:** set `client_max_body_size 0;` in the `server` or `location` block that passes to the proxy, which turns the
  limit off. See [nginx Reverse Proxy](advanced.md#nginx-reverse-proxy).

### A Change to nginx Doesn't Reach Connected Agents

After `nginx -s reload`, agents connected before it behave as before, and nginx's process list shows workers
`shutting down` that never exit.

- **Cause:** a reload leaves each open connection with the old worker it's on, under the old config, until the
  connection ends, and an agent's connection, which its keepalives keep open, doesn't.
- **Fix:** set `worker_shutdown_timeout` in nginx's main context and restart nginx once; from then on, each reload
  hands the agents to the new workers that long after it. See [nginx Reverse Proxy](advanced.md#nginx-reverse-proxy).

### `RESOURCE_EXHAUSTED` When an Agent Connects behind nginx

With `transportFilterDisabled`, the proxy refuses a connect once
`proxy.internal.maxAgentsPerIdentity` (10,000) agents are connected with the same auth identity,
and logs `Refused a connect`. With agent auth off, or on the legacy `proxy.agentToken`, every
agent shares one identity, so the limit counts the whole fleet. The agent keeps retrying, and gets
in once another agent leaves.

- **Fix:** raise the limit, or set it to `0` for none, if the fleet needs more. If it shouldn't,
  look for agents that keep reconnecting, such as ones whose registration is rejected: each attempt
  counts until it is evicted. Giving each team its own `proxy.auth` identity also keeps one team's
  agents from using up another's room. See
  [Transport Filter](configuration/proxy.md#transport-filter).

## The Dashboard behind a Reverse Proxy Stays on `reconnecting…`

The page loads, but its live indicator never turns green, and Scrape now may say `Origin not allowed`. With a login,
the login form says it instead, and the page never loads.

- **Cause:** the reverse proxy doesn't pass the WebSocket handshake's `Upgrade` and `Connection` headers, or passes a
  `Host` header that doesn't match the browser's `Origin`, which the dashboard refuses. Or `allowedOrigins` lists the
  address with another scheme than the browser's, such as `https://` for a page opened over `http`.
- **Fix:** pass both headers, over HTTP/1.1, and the browser's `Host`, or list the dashboard's public address, with the
  scheme the browser uses, in `proxy.dashboard.allowedOrigins`; see
  [Behind a reverse proxy](dashboard-exposure.md#behind-a-reverse-proxy).

## Still Stuck?

- Check what each metric means in [Monitoring](monitoring.md).
- Confirm an option's name in the [CLI Reference](cli-reference.md), and which setting wins: an option overrides an
  environment variable, which overrides the config file, which overrides the built-in default.
- File an issue at
  [github.com/pambrose/prometheus-proxy/issues](https://github.com/pambrose/prometheus-proxy/issues)
  with the proxy's and the agent's logs and the direct `curl -i` output.

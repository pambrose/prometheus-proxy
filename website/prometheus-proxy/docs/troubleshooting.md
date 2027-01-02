---
icon: lucide/life-buoy
---

# Troubleshooting

A symptom-driven guide to the failures Prometheus Proxy most commonly produces, with how to confirm each cause and how
to fix it.

## From the Dashboard { #from-the-dashboard }

If the proxy's [dashboard](web-dashboard.md) is on, find what it shows below. If it isn't, start from
[First Steps](#first-steps), which need nothing turned on.

**The Paths view** gives each path's last status in its Status column, and each earlier failure as a red dot in
History. The Agents view's Recent scrapes give the same statuses.

| The dashboard shows | See |
|---|---|
| <span class="pp-status pp-status--crit">404</span> | [404 Not Found](#404-not-found): the target answered 404 |
| <span class="pp-status pp-status--crit">503</span> | [503 Service Unavailable](#503-service-unavailable) |
| <span class="pp-status pp-status--crit">502</span> | [502 Bad Gateway](#502-bad-gateway) |
| <span class="pp-status pp-status--crit">413</span> | [413 Payload Too Large](#413-payload-too-large) |
| <span class="pp-status pp-status--crit">408</span>, <span class="pp-status pp-status--crit">504</span>, or <span class="pp-status pp-status--crit">499</span> | [408 Request Timeout and Other Timeouts](#scrape-hangs-then-times-out) |
| Another red status | [Prometheus Scrape Returns an Error](#prometheus-scrape-returns-an-error): the target's answer |
| [`gone`](glossary.md#gone) beside the agent | [Agent Can't Connect to the Proxy](#agent-cant-connect-to-the-proxy): the path's agent left |
| No row for the path | [404 Not Found](#404-not-found): no agent has the path |

**The Activity view** is the only place that shows what the proxy refused: a refused agent or path never gets a row
in the Paths or Agents view. It leaves out an agent refused for its `transportFilterDisabled` setting, or for being on
[another agent's connection](#shared-connection): the proxy's log has those.

| The dashboard shows | See |
|---|---|
| `rejected`, with the reason in Detail | [Registration Is Rejected](#registration-is-rejected) |
| [`taken over`](glossary.md#takeover) | [An Agent Is Connected but Serves No Paths](#an-agent-is-connected-but-serves-no-paths) |
| `bad token` | [`UNAUTHENTICATED: Missing or invalid agent token`](#unauthenticated-missing-or-invalid-agent-token) |
| `refused` | [`RESOURCE_EXHAUSTED` When an Agent Connects behind nginx](#resource_exhausted-when-an-agent-connects-behind-nginx) |
| `disconnected` or [`evicted`](glossary.md#stale-agent-cleanup), with no `connected` after it | [Agent Can't Connect to the Proxy](#agent-cant-connect-to-the-proxy) |
| `disconnected`, then `connected`, every minute | [Agents Reconnect Every Minute behind nginx](#agents-reconnect-every-minute-behind-nginx) |

**An agent's [dashboard](agent-dashboard.md)** shows what never reaches the proxy.

| The dashboard shows | See |
|---|---|
| Connection `failing`, with each endpoint's last error | [Agent Can't Connect to the Proxy](#agent-cant-connect-to-the-proxy), or [TLS Handshake Failures](#tls-handshake-failures) |
| A path `refused` or `retrying`, with the proxy's reason | [Registration Is Rejected](#registration-is-rejected) |
| A path `retrying`, taken over by another agent | [An Agent Is Connected but Serves No Paths](#an-agent-is-connected-but-serves-no-paths) |
| `No paths configured or discovered` | [An Agent Is Connected but Serves No Paths](#an-agent-is-connected-but-serves-no-paths) |

## First Steps

Start with what changes nothing. None of these restarts the proxy or an agent, so every team's scrapes carry on.

1. **Scrape the path through the proxy**, bypassing Prometheus, with `curl -i http://<proxy-host>:8080/<path>`. The
   HTTP status narrows down the cause; [Prometheus Scrape Returns an Error](#prometheus-scrape-returns-an-error)
   covers each one.
2. **Read both logs**, the proxy's and the agent's. Each logs the reason for most rejections, at WARN or INFO, and, at
   startup, a WARN for each setting it doesn't know: `… isn't a setting, so it has no effect`.
3. **Use what's already on:**
    - **A dashboard:** start [From the Dashboard](#from-the-dashboard).
    - **The admin endpoints**, on port `8092` on the proxy and `8093` on the agent by default:
      `curl http://<host>:<admin-port>/ping` answers `pong`, and `/healthcheck` answers with the health checks' JSON.
    - **The metrics:** whichever `type` of `proxy_scrape_requests_total` is incrementing, such as `timed_out` or
      `agent_disconnected`, names the failure mode. [Monitoring](monitoring.md#proxy-metrics) says what each means.

!!! warning "Turning on the dashboard, admin, or metrics restarts the proxy"

    The proxy reads whether each is on (`--dashboard`, `--admin`, and `--metrics`, their environment variables, or its
    config file) only as it starts. On a shared proxy, that restart stops every team's scrapes until each agent has
    reconnected and registered its paths again. Do it in a window you announce, as an upgrade is
    ([What a Proxy Restart Interrupts](upgrading.md#what-a-proxy-restart-interrupts)). Turning one on for an agent
    restarts only that agent, which interrupts only the paths it serves.

    Better, turn them on ahead of time, as [Running in Production](production.md#pre-flight-checklist) lists, so
    finding a cause never needs a restart. Set the dashboard's [login](web-dashboard.md#login) first: anyone who can
    reach its port can read it until you do ([Exposing the Proxy Dashboard](dashboard-exposure.md#exposure)).

## The Proxy or Agent Exits at Startup

### `java.net.BindException: Address already in use`

Another process already listens on one of the proxy's ports: the HTTP port Prometheus scrapes (default `8080`),
the agent gRPC port (`50051`), or, when they're enabled, the admin (`8092`), metrics (`8082`), or dashboard
(`8094`) port. The proxy logs the exception and exits with status 1, so a supervisor's restart policy retries it. An
agent does the same when its admin (`8093`), metrics (`8083`), or dashboard (`8095`) port is taken, and an
[embedded agent](embedded-api.md#agentstartasyncagent) throws an `IllegalStateException` with the `BindException` as
its cause, having released the ports it had opened.

- Find what holds the port: `lsof -nP -iTCP:8080 -sTCP:LISTEN` (macOS, Linux) or `ss -ltnp 'sport = :8080'`
  (Linux).
- Stop that process, or move the proxy to a free port with the matching option in the
  [CLI Reference](cli-reference.md).

??? note "Through 4.2.0"

    A proxy whose port was taken logged the error and kept running, holding its admin and metrics ports, so no
    supervisor's restart policy fired.

### `Invalid config filename: …`

The proxy or agent can't read its config file, or one the config requires with `include required(…)`, and exits with
status 1. The line names the config, and then the file and why:

- **`No such file or directory`**: the name is wrong, or is relative to another directory than the process runs in. A
  container runs in `/app`, so mount the file there, or give its full path.
- **`Permission denied`**: the process's user may not read the file. The Docker images run as UID 1001, not root.
- **`Is a directory`**: Docker makes a directory in place of a bind mount's file that isn't on the host. Remove the
  directory, write the file, and make the container again: `docker compose up --detach --force-recreate`.

A file named in `include required("other.conf")` that isn't there ends startup too, with another line and a stack trace:
`Exception: IO - other.conf: … resource not found on classpath: other.conf`. It's looked for beside the file that
includes it, and only then on the classpath: put it there, or correct its name.

An included file the config doesn't require is only skipped, and the log says so: `The config's include "…" can't be
read, so its settings are left out` at WARN, or `… isn't there, so it's skipped` at INFO
([HOCON Basics](configuration/index.md#hocon-basics)).

??? note "Through 4.11.0"

    The line named only the config, with no reason, and a skipped include wasn't logged.

### `Invalid configuration: …`

A setting failed a check at startup. The line names the setting and why it was refused: fix it and start again. A
standalone proxy or agent logs this one line and exits with status 1. An
[embedded agent](embedded-api.md#agentstartasyncagent) throws a `ConfigLoadException` with the same reason. When the
setting came from the app's environment through
[`fromEnvironment()`](embedded-agent.md#settings-from-the-environment), the line names the variable too, as in
`Invalid configuration: PROMETHEUS_PROXY_CERT, read by fromEnvironment() for agent.tls.trustCertCollectionPem:
trustCertCollectionPem is neither PEM text nor the base64 of PEM text`: fix the variable.

The proxy refuses to start with:

- **A timeout or limit out of range:** a `proxy.http.idleTimeoutSecs` of `0`, or a negative value other than `-1`
  (`0` never turned the timeout off; `-1` gives the default, 45 seconds;
  [Proxy Configuration](configuration/proxy.md)), or a negative `proxy.internal.maxTargetUrlLength`,
  `proxy.internal.maxAgentsPerIdentity`, `proxy.internal.maxPathsPerIdentity`, or `proxy.internal.maxLabelsPerPath`.
- **An auth identity it can't use:** a `proxy.auth` identity named `legacy-agent-token`, the name the legacy shared
  token has, or a path pattern no path can match: one with a `/` after its leading one, such as `team_a/*`, a blank
  one (`""` or `"/"`), or one with whitespace, a control or invisible formatting character, or `#`
  ([Security](security/index.md#per-agent-identities-and-path-authorization)).
- **An agent token of line breaks alone:** the shared token, `proxy.agentToken`, or an identity's, which counts as empty
  ([What a Token Can Hold](security/index.md#what-a-token-can-hold)).
- **A service discovery address it can't serve:** a `targetPrefix` with a query, a fragment, a port outside
  1-65535, or an encoded `/` (`%2F`) in its path, or, with service discovery on, a `proxy.service.discovery.path` of
  whitespace, `/` alone, or more than one leading slash ([Prometheus Service Discovery](service-discovery.md)).
- **A private key that isn't its certificate's:** the line names both settings
  ([Private Keys](security/tls.md#private-keys)).
- **A dashboard entry it can't use:** a `proxy.dashboard.links` entry, or an `icon` it doesn't have
  ([Links](web-dashboard.md#links)), or a `proxy.dashboard.screens` list the screens page can't use, such as a screen
  whose `url` is empty, as an unset variable leaves it ([Startup Checks](screens-page.md#startup-checks)).

The agent refuses to start with:

- **A path the proxy refuses:** a `pathConfigs` path with whitespace, a control character, an invisible formatting
  character, `?`, or `#`, or a `pathConfigs` path or `agent.metrics.proxyPath` of more than one segment, such as
  `app/metrics` or `//metrics`, or that is `.` or `..` ([Path Rules](configuration/agent.md#path-rules)).
- **A proxy endpoint it can't dial:** one with no host, such as `:50051` or `[]`, or with anything after its host and
  port, such as `https://proxy.example.com/`, or a host that can't be one, such as `127.1`. Write only the host and
  port, as `proxy.example.com:443` ([Proxy Connection](configuration/agent.md#proxy-connection)).

Either refuses to start with a TLS certificate, key, or trust collection file it can't read, or with a private key it
can't use, such as one with a passphrase ([Private Keys](security/tls.md#private-keys)). So does either with an agent
token that has a character a gRPC header can't carry, such as a tab, an accented letter, or a line break before its end
([What a Token Can Hold](security/index.md#what-a-token-can-hold)).

??? note "Which release added these"

    Through 4.4.2, some of these settings ended in an uncaught exception's stack trace instead of the one line. Most of
    the checks came in 4.5.0. A negative `proxy.internal.maxPathsPerIdentity` or `proxy.internal.maxLabelsPerPath`
    fails startup from 4.7.0. These fail it from 4.8.0: a `proxy.auth` path pattern with a `/`, the service discovery
    path, a path of more than one segment, the agent's proxy endpoint, the screens, and a TLS file the proxy or agent
    can't read, which ended in a stack trace before. Through 4.11.0, a proxy started with a private key that isn't its
    certificate's, and then failed every agent's TLS handshake, and the proxy and the agent took an agent token with any
    character in it. An agent started with a `/` after its proxy's host too, and then dialed port 443 with TLS, or 80
    without, whatever port its log named; and it exited with `Invalid host or port` for a host with an underscore, which
    later releases connect to.

## The Proxy or Agent Ends with Status 3 { #out-of-memory }

Its heap ran out, and its log's last line says so:

``` { .text .pp-output title="The proxy's or the agent's log" }
Terminating due to java.lang.OutOfMemoryError: Java heap space
```

A proxy or an agent whose heap has run out can go on running without serving anything. So the Docker images, the Helm
charts, the Homebrew formulas, and the docs' [systemd unit](production.md#running-as-a-service) run the JVM with
`-XX:+ExitOnOutOfMemoryError`, which ends it at once. A restart policy then starts it again. When it's the proxy, every
agent connects again once it's back.

If it happens again:

- **Give it more heap.** [Heap](scaling.md#heap) says how much a proxy needs. An agent needs room for each answer it
  reads, of up to `agent.http.maxContentLengthMBytes`, times the scrapes it runs at once,
  `agent.http.maxConcurrentClients`.
- **Lower a limit you raised**, those two on the agent, or the proxy's `proxy.internal.maxUnzippedContentSizeMBytes` and
  `proxy.internal.maxInFlightResultMBytes`.
- **Check who can reach the proxy's scrape port and the dashboards**, as the
  [Security Model](security/index.md#security-model) says.

A container that ends with status 137, `OOMKilled` in Kubernetes, went past its memory limit instead: see
[Heap](scaling.md#heap).

??? note "Through 4.11.0"

    The process could go on running, often without serving anything, or end with status 0, which a restart policy of
    `on-failure` takes for a clean stop.

## Agent Can't Connect to the Proxy

An agent that can't connect never appears on the proxy's dashboard. Its direct agent dashboard's
[Connection view](agent-dashboard.md#the-connection-view) shows each proxy endpoint, in failover order, with the last
error the agent got connecting to it, so a proxy that's down, a wrong port, a refused token, and a TLS mismatch each
show there, not only in the agent's log. Turn it on with the agent's `--dashboard` and open it on the agent's port,
`8095` by default: a [relayed agent dashboard](screens-page.md#agent-screens) comes only through the connection that's
failing. Turning it on restarts the agent, but an agent that can't connect serves no path to interrupt.

The line the agent logs, `Cannot connect to proxy at <host:port> using …`, ends with the same error, which says why:

| The line ends with | Cause and fix |
|:--|:--|
| `Connection refused`, `UnknownHostException`, `connection timed out`, or `DEADLINE_EXCEEDED` | The agent can't reach the proxy ([Connection Refused / Timeouts on the gRPC Port](#connection-refused-timeouts-on-the-grpc-port)) |
| `Network is unreachable` | The agent's machine has no route to an address of the proxy's. For a name with several, this is only the last one the agent tried, often an IPv6 one from a container without IPv6. The agent's next line, seconds later, usually has the real reason, and the proxy's IPv4 address in place of its name shows it |
| `not an SSL/TLS record` | The agent has TLS settings and the proxy has none: give the proxy a certificate, or take the agent's settings out. If the proxy has one, it may be in an Istio mesh, whose sidecar can't read TLS on the agent port ([In a Service Mesh](kubernetes.md#in-a-service-mesh)) |
| `Network closed for unknown reason` | Often the reverse: the proxy serves TLS, and the agent, `using plaintext`, has no TLS settings |
| `unable to find valid certification path`, `No subject alternative … matching <host> found`, or `CERTIFICATE_REQUIRED` | One side refused the other's certificate, or the lack of one ([TLS Handshake Failures](#tls-handshake-failures)) |

The agent logs the line as a warning when it first fails, when the cause changes, and every 10 minutes while it lasts.
The tries in between, every few seconds, go to `DEBUG`.

Through 4.11.0 the line ends with gRPC's `UNAVAILABLE: io exception` for most of these, with the cause in the stack
trace under it, and a change from one of them to another isn't a new warning.

### Connection Refused / Timeouts on the gRPC Port

- Check that the agent's proxy address (`--proxy`, `PROXY_HOSTNAME`, or `agent.proxy.hostname`, with a port when it
  isn't the default `50051`) reaches the proxy from the agent's host. In Kubernetes, that's usually a `LoadBalancer`
  Service's host; see [Kubernetes](kubernetes.md#exposing-grpc-to-remote-agents).
- Check that a firewall or security group lets the agent connect out to the proxy's gRPC port.
- gRPC runs over HTTP/2, so an L7 reverse proxy, load balancer, or ingress in front of the proxy must speak HTTP/2 and
  gRPC.

### Through an HTTP Proxy { #through-an-http-proxy }

An agent that [goes out through an HTTP proxy](configuration/agent.md#going-out-through-an-http-proxy) says so in the
line it logs, `Cannot connect to proxy at <host:port> using … through the HTTP proxy at <host:port> (HTTPS_PROXY)`,
which ends with why:

| The line ends with | Cause and fix |
|:--|:--|
| `status: 407 Proxy Authentication Required` | The HTTP proxy wants a login, or refused the one it got. Put it in the URL, percent-encoded. One that takes only NTLM or Kerberos won't take the agent's Basic auth |
| `status: 403 Forbidden` | It doesn't tunnel to that host or port. Many allow only 443: serve the agent port there, or have it allow 50051 |
| `status: 503`, or another 5xx | It couldn't reach the Prometheus Proxy, or find its name, as with a container's: see [Docker's HTTP Proxy](docker.md#dockers-http-proxy) |
| `UnknownHostException`, `Connection refused`, or `connection timed out` | The agent can't reach the HTTP proxy itself |

If the line names no HTTP proxy where you expect one, look for the `httpProxy:` line the agent logs as it starts.
`(none)` means that `HTTPS_PROXY` isn't in the agent's environment, that `NO_PROXY` covers the Prometheus Proxy's host,
or that the JVM's `-Dhttps.proxyHost` is set, which the agent leaves in charge.

An agent that used to connect directly, and stops after an upgrade from 4.11.0 or earlier, may have an `HTTPS_PROXY` it
didn't read before, which [Docker sets in a container](docker.md#dockers-http-proxy) when its own config names an HTTP
proxy. Add the Prometheus Proxy's host to `NO_PROXY`.

### `UNAUTHENTICATED: Missing or invalid agent token`

The proxy has an agent token configured and the agent's token is missing or doesn't match.

- **Where it shows:** the agent logs it at ERROR, without a stack trace, as
  `The proxy at <host:port> refused the agent's token (...)`, or, with no token,
  `The proxy at <host:port> requires an agent token, and the agent sends none (...)`, followed by where the token is
  set. It logs it on its first attempt, again every 10 minutes while it lasts, and again once it has connected in
  between, as after a failover; its reconnects every few seconds are at DEBUG. It keeps retrying, since a token
  changed on the proxy can make the rejection go away. The proxy logs
  `Refused an agent from <host> (UNAUTHENTICATED): it sent an unknown agent token` (or `no agent token`) at WARN, at
  most once a minute for each host and twenty a minute in all, the rest at DEBUG. Its dashboard's Activity view shows a
  `bad token` row naming the host, and the agent's [Connection view](agent-dashboard.md#the-connection-view) shows the
  error beside the endpoint.

- **Fix:** set the **same** `--agent_token` / `AGENT_TOKEN` on the agent as on the proxy, or, with
  [per-agent identities](security/index.md#per-agent-identities-and-path-authorization), the token of the agent's
  `proxy.auth` identity. An [embedded agent](embedded-agent.md)'s is its builder's `token()`, which
  `fromEnvironment()` reads from `PROMETHEUS_AGENT_TOKEN`; the agent's own `AGENT_TOKEN`, if the app's environment has
  one, takes precedence over it. An empty token on the proxy disables the check only when no `proxy.auth` identities
  are configured. A token read from a file usually ends in a line break, which a proxy or an agent through 4.11.0 can't
  use: take it out of the token, or upgrade both. See
  [Security](security/index.md#agent-authentication-pre-shared-token).

??? note "Through 4.6.0"

    The agent logged a WARN with a stack trace on every refused attempt, and the proxy logged no refused token: only
    its dashboard's Activity view showed one.

## Prometheus Scrape Returns an Error

Scrape the path directly with `curl -i` and match the status. (`curl -I` sends a `HEAD`, which the proxy answers without
a scrape: a 405 for a path an agent serves, and a 404 for any other.) A non-2xx status the target answers with passes
through to Prometheus. Each cause below gives, in parentheses, the `type` it counts as in
`proxy_scrape_requests_total`, which tells apart causes that share a status. A target's status counts as
`path_not_found` for a 404, `upstream_timed_out` for a 408 or 504, `content_too_large` for a 413, and `upstream_error`
for any other; the agent's own 404, timeout, and size limit count the same way.

### `404 Not Found`

The proxy has no usable mapping for that path, or the target answered 404.

- **`metrics_path` mismatch** (`invalid_path`, no agent has the path): Prometheus's `metrics_path` must equal the
  agent's `path` exactly, with a single leading slash and none at its end: a `path` of `app1_metrics` in the agent is
  `metrics_path: '/app1_metrics'` in Prometheus. The proxy logs `Invalid path request` with the path it was asked for.
  A `metrics_path` of `/` names no path, and counts as `missing_path`.
- **Multi-segment path**: a registered `path` containing an embedded `/` is rejected at
  registration with `Invalid path: /app/metrics (a path is one segment, …)`, and
  scrapes 404 (`invalid_path`). Use a single segment, such as `app_metrics`, not `app/metrics`. The agent refuses
  such a path itself, as it does one with a second leading slash (`//app_metrics`): a
  `pathConfigs` entry at startup, and a discovery entry when it reads the file.
- **Agent not registered** (`invalid_path`): confirm the agent started cleanly and registered the path, with
  `proxy_path_map_size` and the agent's log. The dashboard's Paths view has no row for the path, and its Activity
  view shows a `rejected` row if the proxy refused it.
- **Agent gone** (`invalid_agent_context`, every agent on the path has left): the proxy hasn't removed the path yet.
  That lasts only a moment, as the path's last agent leaves. After it, the scrape counts as `invalid_path`, and the
  dashboard's Paths view marks the path `gone`. Check `proxy_agent_map_size` and whether the agent is up.
- **Target answered 404** (`path_not_found`): the agent reached the target, but the path's `url` names a page the
  target doesn't serve. Check the `url` in the agent's config. If it's right, and the proxy runs in a service mesh, or
  behind another front end that sends several agents' calls over one connection, the scrape may have reached another
  agent, which has no such path: see [In a Service Mesh](kubernetes.md#in-a-service-mesh).

### `503 Service Unavailable`

The path is known but cannot be served right now, or the agent couldn't reach the target.

- **Proxy shutting down** (`proxy_stopped`): the proxy is stopping, and answers no more scrapes.
- **Agent disconnected** (`agent_disconnected`): the path's agent left before or during the scrape, whether it
  disconnected, was evicted, or lost the path to another agent. It's expected, and brief, while an agent restarts.
  Consolidated mode keeps a path answering while one of its agents is down, when each agent scrapes a separate instance
  of the service; see [Consolidated Mode](advanced.md#consolidated-mode).
- **Agent didn't answer in time** (`timed_out`): the proxy stopped waiting for the agent; see
  [408 Request Timeout and Other Timeouts](#scrape-hangs-then-times-out).
- **Agent not taking requests** (`agent_backlog_full`): the proxy's queue for the agent already holds twice
  `proxy.internal.scrapeRequestBacklogUnhealthySize` scrapes. Either the agent is still registering its `pathConfigs`,
  as one with many paths far from its proxy can be ([two ways around it](production.md#high-availability)), or it has
  stopped answering. A busy agent still takes requests: [A Busy Agent](monitoring.md#a-busy-agent) says how to find one.
- **Proxy busy** (`proxy_in_flight_limit`, `proxy_identity_in_flight_limit`, `proxy_result_bytes_limit`):
  `proxy.internal.maxInFlightScrapeRequests` scrapes are in flight across all agents, or the scrapes counted against the
  path's identity hold their share of them, `maxInFlightScrapeRequestsPerIdentity`, or the results and unzipped bodies
  in flight, all of them or the identity's, hold as much as `maxInFlightResultMBytes` allows. See
  [Performance Tuning](advanced.md#performance-tuning) and [Internal Settings](configuration/proxy.md#internal-settings).
- **Target unreachable** (`upstream_error`): the agent couldn't connect to the target, as when it is down or its name
  doesn't resolve, or refused its certificate, and answered 503 itself. The agent's log says why, and
  [TLS Handshake Failures](#tls-handshake-failures) what to do about a certificate. The agent counts these in
  `agent_scrape_request_count_total{type="failure"}`, and a 503 the target answered with as `unsuccessful`.
- **Target up directly but not through the agent** (`upstream_error`): the target's answer doesn't say where it ends. It
  has no `Content-Length`, isn't chunked, and is in HTTP/1.1 without a `Connection: close` header, as a small
  hand-written exporter's or a shell script's can be. Prometheus reads such an answer until the connection closes, and
  the agent can't. The agent's log says:

    ```text
    Scrape of http://localhost:8000/metrics failed [IOException: The target's body ended early: Failed to parse request body: request body length should be specified, …]
    ```

    Any one of these in the target fixes it: send `Connection: close`, send a `Content-Length`, or answer in HTTP/1.0.

- **Compressed body the agent can't read** (`upstream_error`): the agent asks a target for no compression, and unzips a
  body gzipped all the same. It fails one in another encoding, such as `deflate` or `br`, and one whose gzip is damaged
  or cut short. The agent's log says `The agent can't undo the Content-Encoding of the target's body`, and names the
  encoding, or `The target's gzipped body can't be unzipped`. Have the target compress its metrics only when it's asked
  to. On a path with a [metric filter](configuration/agent.md#metric-filtering), a gzipped body that the target serves
  as text, with no `Content-Encoding`, fails too, logged as `the path's metric filter can't read the target's body`:
  have the target send the header. A [Go](go-agent.md) agent, which reads a handler's answer in-process, fails a gzipped
  one too, and its log says `the path's handler answered in the encoding`, and names it.

### `502 Bad Gateway`

- **Target error** (`upstream_error`): the target itself answered 502; check the target.
- **Unusable response** (`invalid_response`): the agent answered, but a chunk or summary failed validation, or it
  reported a status the proxy can't serve: one outside 200–599, or a 204, 205, or 304, which can't carry the body the
  proxy always sends. Check `proxy_chunk_validation_failures_total` and the proxy log, which names the status, at most
  once a minute for the path. A gzipped result the proxy can't unzip counts as `invalid_gzip`.
- **No agent's answer can be served** (`invalid_response`): on a [consolidated](advanced.md#left-out-answers) path, the
  first agent sent a web page, JSON, or OpenMetrics without its last line, `# EOF`, and no other agent's answer can be
  served. The proxy log names each agent that sent one, and says which. While one agent's answer can be served, the path
  answers with it, and the others are only counted and logged.
- **Zipped payload too large** (`invalid_response`): a result sent in chunks passed
  `proxy.internal.maxZippedContentSizeMBytes` (default `5`) before it was unzipped, and the proxy log says `Zipped
  content size … exceeds maximum allowed size`, at most once a minute for the agent's connection. Raise the limit for a
  target with that much to send.

### `413 Payload Too Large`

The scrape body exceeded a configured size limit.

- **Agent side:** raise `agent.http.maxContentLengthMBytes` (default `10`), which also limits the unzipped size of a
  body the target gzipped. Outcome label `content_too_large`. A [Go](go-agent.md) or [Rust](rust-agent.md) agent's limit
  is 10 MiB too, but no setting changes it, so split the program's metrics across several paths.
- **Proxy side:** raise `proxy.internal.maxUnzippedContentSizeMBytes`, the limit on a result's size once it's
  unzipped, which holds a body the agent sent without gzip too; `0` rejects every result. It holds the bodies of a
  [consolidated](advanced.md#consolidated-mode) path's agents together, so only the agent whose body passes what the
  others' leave answers 413, and the path answers with the rest. Outcome label `payload_too_large`.
- The two limits are independent, and both answer with a 413: the outcome label tells you which one rejected the
  scrape.

### `408 Request Timeout` and Other Timeouts { #scrape-hangs-then-times-out }

A scrape that hangs ends at the agent's timeout, Prometheus's, or the proxy's, whichever is first, and its status says
which. The agent's `scrapeTimeoutSecs` is 15 seconds by default, and Prometheus's `scrape_timeout` is 10, so by default
a target that never answers ends at Prometheus's, as a `client_cancelled`. To see a 408 for it instead, set
`scrapeTimeoutSecs` below the job's `scrape_timeout`.

- <span class="pp-status pp-status--crit">408 Request Timeout</span> (`upstream_timed_out`): the agent answered in time,
  to report that its fetch of the *target* ran out of time: the target is slow, or the agent's connection to it never
  completed. A 408 or 504 the target answers itself passes through, with the same label. Fix the target, or raise the
  agent's `scrapeTimeoutSecs` (default `15`). The agent also stops at Prometheus's `scrape_timeout`, which Prometheus
  sends in `X-Prometheus-Scrape-Timeout-Seconds`, so raise that too. The agent passes the timeout it enforces on to
  the target in the same header, so exporters that size their work by it, such as blackbox_exporter, finish within it.
- <span class="pp-status pp-status--crit">499</span> (`client_cancelled`), on the dashboard and in the proxy's
  metrics only: Prometheus hung up at its `scrape_timeout`, before the agent answered, so no status reached it,
  and Prometheus records a timeout. A target slower than that timeout ends this way, and so does a frozen or saturated
  agent.
- <span class="pp-status pp-status--crit">503 Service Unavailable</span> (`timed_out`): the agent never answered the
  proxy at all, because it's unresponsive or the link to it is broken, and the proxy stopped waiting: a second after
  the client's timeout, for a client the proxy didn't see hang up, or after
  `proxy.internal.scrapeRequestTimeoutSecs` (90s) for one that sends no timeout, as `curl` doesn't. Check the agent is
  still connected (`proxy_agent_map_size`).
- **On a [consolidated](advanced.md#consolidated-mode) path**, each agent's part of the scrape ends up to half a second
  before Prometheus's timeout, so Prometheus still gets the other agents' metrics. A target that never answers counts as
  `upstream_timed_out`, and an agent that never does as `timed_out`. The path answers with an error only when none of
  its agents has metrics to give.
- Any of them can mean the agent is saturated: raise `agent.http.maxConcurrentClients` (default `1`) so scrapes run in
  parallel, and watch `agent_scrape_queue_wait_seconds`, how long they wait for their turn. The proxy's queue wait and
  backlog [don't show a busy agent](monitoring.md#a-busy-agent). See
  [Performance Tuning](advanced.md#performance-tuning). A scrape's wait for its turn counts toward Prometheus's
  timeout, so the agent answers one that ran out of time as it waited with a 408, without asking the target, and logs
  that it `waited … for its turn`.
- For a [Go agent](go-agent.md#settings), the settings are the `ScrapeTimeout` (15 seconds by default) and
  `MaxConcurrentScrapes` (4) of its `Config`, and for a [Rust agent](rust-agent.md#settings), its builder's
  `scrape_timeout` and `max_concurrent_scrapes`, with the same defaults. Either logs each 408 as `A scrape failed`.

## Registration Is Rejected

The proxy refuses the path, logs the reason, and tells the agent, whose log and
[dashboard](agent-dashboard.md#the-paths-view) show it too. The proxy's Activity view shows the first refusal as a
`rejected` row, with the reason in its Detail column; a path waiting to be taken back shows there as `taken over`
instead.

| Log reason                                                  | Cause / fix                                                                 |
|:------------------------------------------------------------|:----------------------------------------------------------------------------|
| `Invalid path: /… (a path is one segment, with no '/' or '\' after its leading one, encoded or not)` | The `path` contains a `/` after its leading one, or a `\`, either one percent-encoded or not. Use one segment. |
| `Invalid path: /… ('…' can't appear in a scrape's request path)` | The `path` contains whitespace, a control character, `?`, or `#`, which no scrape can reach. Rename it. |
| `Invalid path: /… ('…' is an invisible formatting character, which can make a path read as another)` | The `path` contains a character such as U+202E or a zero-width space, often pasted in by accident. Retype it. |
| `Invalid path: /… (a path can't be '.' or '..', encoded or not, which a server resolves to another path)` | The `path` is a dot segment, its dots percent-encoded or not, perhaps followed by `;` parameters. Rename it. |
| `Consolidated agent rejected for non-consolidated path`     | A [consolidated](glossary.md#consolidated-mode) agent tried to join a path another agent owns non-consolidated. Make **all** agents for the path consolidated, or none. |
| `Non-consolidated agent rejected for consolidated path`     | A non-consolidated agent tried to join a consolidated path. Make **all** agents for the path consolidated, or none. |
| `Agent identity '…' denied registration of path /…` (the agent logs `… is not authorized to register path /…`) | The path matches none of the `paths` patterns of the agent's [`proxy.auth` identity](security/index.md#per-agent-identities-and-path-authorization). Add a pattern that covers it, or rename the path. |
| `Path /… is served by identity '…'; identity '…' cannot take it over` (or `join it`; the agent logs `served by another identity`, not which) | A live agent of another identity serves the path. The agent retries. Once that agent has been gone for 30 seconds (`proxy.internal.freedPathNoticeDelaySecs`), the proxy tells the last agent of each other identity to ask for the path, which then asks for it again at once; any other asks at its next try, within 5 minutes. To move the path, stop the old agent; for both to serve it, give them the same identity and consolidated mode. |
| `Path /… is served by agentId … (…), of another launch; agentId … takes it back once that agent leaves` (INFO) | Not a fault. Another agent took the path over, and this one, told so, is waiting to take it back; see [An agent is connected but serves no paths](#an-agent-is-connected-but-serves-no-paths). |
| `Path /… is N characters, over proxy.internal.maxPathLength (…)` | Shorten the path, or raise the limit ([Internal Settings](configuration/proxy.md#internal-settings)). |
| `Labels for path /… are N bytes, over proxy.internal.maxLabelsSizeBytes (…)` | Trim the path's `labels`, or raise the limit. |
| `Path /… has N labels, over proxy.internal.maxLabelsPerPath (…)` | Drop some of the path's `labels`, or raise the limit. |
| `Agent … already serves N paths, the proxy.internal.maxPathsPerAgent limit (…); path /… refused` | Spread the paths across more agents, or raise the limit. |
| `Path /… already has N agents, the proxy.internal.maxAgentsPerPath limit (…); agent … refused` | The [consolidated](advanced.md#consolidated-mode) path has as many live agents as the limit allows. The agent retries, and registers the path once one of them leaves. Raise the limit, or serve the path from fewer agents. |
| `The agents of identity '…' already serve N paths, the proxy.internal.maxPathsPerIdentity limit (…); path /… refused` (or `with no auth identity`) | The agents that share the identity hold that many paths together; with agent auth off, or only the legacy `agentToken`, that's every agent. Raise the limit, or split the agents across identities. |
| `Path /…, about N KB of memory, refused: the paths of the agents of identity '…' hold … of the … proxy.internal.maxPathMBytesPerIdentity allows` (or `the proxy's paths hold … proxy.internal.maxPathMBytes allows`) | The identity's paths, or every path, hold as much memory as their [budget](configuration/proxy.md#internal-settings) allows, as the proxy estimates it. The agent retries, and registers the path once enough paths go to make room. Trim the paths' labels, split the agents across identities, or raise the budget. |
| `The result of scrapeId: …, of path /…, isn't kept: the in-flight results from the agents of identity '…' hold … of the … proxy.internal.maxInFlightResultMBytesPerIdentity allows` (or `the in-flight results hold … proxy.internal.maxInFlightResultMBytes allows`; proxy, at most once a minute for each identity) | The results of the scrapes in flight and their unzipped bodies, the identity's or every one, hold as much as their [budget](configuration/proxy.md#internal-settings) allows, so the scrape failed with a 503 `proxy_result_bytes_limit`. Raise the budget or the proxy's heap, or have fewer large scrapes in flight at once. |
| `A metric series of path /…, for …, isn't recorded: …` (proxy, at most once a minute for each identity) | A path's scrape ended in a way, or sent a body in an encoding, it has no metric series for yet, with its identity's paths, or every path, at their budget. The scrape succeeds; only its series is missing. As above. |
| `The agents of /… answered in more than one format: serving …, and leaving out the bodies of agentId … (…, …)` (proxy, at most once a minute for the path) | The agents of a [consolidated](advanced.md#consolidated-mode) path answered in different formats, OpenMetrics and the text format, which Prometheus can't parse joined, so the proxy served only the bodies in the format of the first that answered with metrics, and the named agents' series are missing. Have the path's agents scrape targets that serve the same format. |
| `Leaving the answer of agentId … (…) out of /…: it's a page (text/html), not metrics` (proxy, at most once a minute for the path and agent) | One agent of a [consolidated](advanced.md#left-out-answers) path got a web page or JSON from its target, often a login or error page sent with a 200, so its series are missing. Check the `url` of that agent's path, and what its target answers there. |
| `Leaving the answer of agentId … (…) out of /…: it's OpenMetrics without the # EOF line that ends it, …` (proxy, as above) | That agent's target sent an answer that was cut short, or never ends its OpenMetrics with the `# EOF` line the format requires. Fix the target, or have it serve the text format. |
| `Invalid path: /… is the service discovery path, which the proxy serves itself` | The proxy serves that path itself, as it does `favicon.ico` and, when enabled, the [Blitz verification path](service-discovery.md#labels). Rename it. |

See [Consolidated Mode](advanced.md#consolidated-mode) for the all-or-nothing rule. The agent retries the
consolidation and identity conflicts, and a path another agent took over, which clear once the agents serving the path
leave; it doesn't retry the others while it stays connected.

The proxy logs the first rejection of a path for an agent connection at WARN, and an identical repeat at
DEBUG, since an agent retries a rejection that can clear, and a lasting conflict would otherwise fill the log.
A multi-segment path is logged at ERROR, and a path the agent's identity may not register at WARN, each time, as the
agent retries neither. To see every attempt, set `io.prometheus.proxy.ProxyPathManager` to DEBUG. The agent logs its
side of the same conflict, so its log shows whether it is still retrying.

### An Agent Is Connected but Serves No Paths

The agent has nothing to serve, it has no paths from its discovery file yet, or another agent took its paths over. The
logs say which.

**An agent with nothing to serve** logs a WARN as it starts:

``` { .text .pp-output title="The agent's log" }
The agent has nothing to serve: it has no path, no in-process source, and no discovery. If its config file lists paths, check that they're under pathConfigs, inside agent { }
```

A config file's settings have to be inside `agent { }`. The agent takes anything outside it, or under a mistyped name
such as `agents { }`, for a value the config defines for its substitutions, so it doesn't warn about that setting. Move
the settings inside. An [embedded agent](embedded-agent.md#configuring-in-code) whose code adds no path and no source
logs the same line.

??? note "Through 4.11.0"

    The agent logged only that it had connected.

**An agent whose paths come from a [discovery file](configuration/agent.md#dynamic-target-discovery)** serves none of
them until it has read the file. When it can't, or the file has no `paths` key, as an empty one doesn't, it logs a WARN
with the reason below it:

``` { .text .pp-output title="The agent's log" }
Path discovery reconcile failed; keeping the paths last read
java.io.IOException: /etc/prometheus-proxy/targets.conf has no paths key: it's still being written, or the key is mistyped. For no paths, write paths = []
```

Its [dashboard](agent-dashboard.md) shows the failed read too. The agent reads the file again every
`agent.discovery.reconcileIntervalSecs`, 30 seconds unless you set it, so mend the file, and its paths follow.

**An agent whose paths were taken over** lost them to another agent, which registered the same paths without
consolidated mode: the later registration serves a path, and the agent it displaced stays connected without it. The
proxy logs it at INFO:

``` { .text .pp-output title="The proxy's log" }
agentId 3446402293664822 keeps its connection without paths after agentId 3446402293664823, of another launch, took over /orders_metrics; ...
```

The proxy's dashboard shows a `taken over` row in its Activity view, naming the agent the path came from. The proxy
tells the displaced agent, which logs a WARN naming the agent that took the path, and its
[dashboard](agent-dashboard.md) shows the path `retrying`, taken over by that agent. It takes the path back once no
agent serves it, within seconds, without reconnecting, and never while the other agent does, even after its
connection drops and it reconnects, or it comes back from another of its `agent.proxy.endpoints`. If the other agent's
machine died, the proxy takes up to about a minute to notice
([`proxy.internal.maxAgentInactivitySecs`](configuration/proxy.md#internal-settings)), and the path waits for that. The
displaced agent's `agent_paths_waiting{reason="taken_over"}` gauge counts the paths it waits for, and
`agent_path_takeovers_total` each takeover ([Agent Metrics](monitoring.md#agent-metrics)); Prometheus reads them through
its metrics port, or a metrics path the other agent doesn't serve too.

If the proxy refuses to give the path back for a cause that can't clear, such as an identity no longer allowed it, the
agent stops waiting for it, and the dashboard shows it `refused`. It asks again once it reconnects, still without taking
the path from an agent that serves it. An agent left with no static path served, none to retry, and no discovery then
reconnects rather than stay connected to a proxy that serves none of its paths; as at any connect, a proxy that refuses
every one of its static paths sends such an agent on to the next in `agent.proxy.endpoints`. With
`agent.discovery.enabled`, the agent stays connected, to register its discovered paths.

If both agents should serve the paths, as an app's replicas should, set `agent.consolidated = true` on each
(`Consolidated` in a Go agent, and `consolidated` in a Rust one), and give each one's series
[a label that tells them apart](cloud-platforms.md#a-label-for-each-instance), or Prometheus drops the second agent's as
duplicates. Or give each agent a separate path. If only one should, remove the paths from the other's config, or stop
it.

A displaced [Go](go-agent.md#when-another-agent-takes-a-path) or [Rust](rust-agent.md#when-another-agent-takes-a-path)
agent takes its path back the same way. It has no dashboard or metrics to show the path waiting, so read its log.

??? note "With an agent or proxy from 4.6.0 or earlier"

    The proxy tells the displaced agent only when both are from 4.7.0 or later. (A Go or Rust agent, whose versions are
    separate, needs only the proxy to be.) Otherwise the displaced agent shows the path as registered, and takes it back
    only when it reconnects. Through 4.4.2, the proxy disconnected the displaced agent instead, so the two took the
    paths from each other in turn, each reconnecting every few seconds.

??? note "With an agent from 4.11.0 or earlier"

    The displaced agent can take the path back while the other still serves it, in two cases: when it comes back from
    another proxy, where the path was free, and when it reconnects after a proxy refused it the path for a cause that
    can't clear. Stop the agent that shouldn't serve the path, or upgrade it.

## TLS Handshake Failures

- **Untrusted certificate**: the side validating the certificate needs the CA that signed it in its
  `trustCertCollectionFilePath`. The agent logs `unable to find valid certification path to requested target`.
- **Host name not in the certificate**: the certificate's SAN must match the host name the agent dials, or the agent
  must set `tls.overrideAuthority` to a name it does carry, as the test fixtures set `foo.test.google.fr`. The agent
  logs `No subject alternative … matching <host> found`.
- **A proxy whose name has an underscore**, such as `prom_proxy`: Java can't check a certificate for such a name, so the
  agent warns as it starts that it can't connect with TLS, and then logs `Contains non-LDH ASCII characters`. Set
  `agent.tls.overrideAuthority` to a name without an underscore that the certificate carries
  ([Override Authority](security/tls.md#override-authority)).
- **Mutual TLS**: the **agent** must also present a certificate and key, with `certChainFilePath` and
  `privateKeyFilePath`, and the proxy must trust the CA that signed it. The proxy rejects an agent configured for
  server-only TLS, which logs the alert it's sent, `TLSV1_ALERT_CERTIFICATE_REQUIRED`.
- **The proxy's key isn't its certificate's**: through 4.11.0 the proxy started all the same, and each agent logs
  `TLSV1_ALERT_INTERNAL_ERROR`. Later releases refuse to start, and name both settings.
- For HTTPS **scrape targets** signed by a private CA, point the agent at
  `--https_truststore` rather than disabling validation with `--trust_all_x509`.
- **The target's certificate must name the URL's host name, or address, in its subjectAltName**: the agent's log says
  what the certificate names. Put one of those in the path's `url`, or give the target a certificate that names what's
  there ([What a Target's Certificate Must Name](security/index.md#what-a-targets-certificate-must-name)).
- **`Negotiation failed due to EOS`, for a scrape target**: most often, the target asks for a client certificate, and
  the agent [has none to show](security/index.md#targets-that-ask-for-a-client-certificate).

See [TLS Setup](security/tls.md) and the [example configs](examples.md).

## Metrics or Admin Endpoints Don't Answer

The endpoints are **disabled by default**, so their ports refuse connections until you enable them with
`--admin` / `--metrics` (or `ADMIN_ENABLED=true` / `METRICS_ENABLED=true`). Enabling one restarts the process, and on
the proxy, that interrupts every team's scrapes
([What a Proxy Restart Interrupts](upgrading.md#what-a-proxy-restart-interrupts)).

A 404 means the port is up but serves no such path: scrape `/metrics` on the metrics port (`8082` proxy, `8083`
agent), and `/ping`, `/healthcheck`, `/version`, and `/threaddump` on the admin port (`8092` proxy, `8093` agent).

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

### An Agent Looks Connected, but Its Scrapes Time Out

The proxy and the agent both show the agent as connected, its heartbeats go on, and every scrape of it times out.

- **Cause:** once an agent has made 1,000 calls on a connection, nginx's default `keepalive_requests`, nginx takes no
  more on it. The agent's heartbeats go over a new connection, while its streams, which carry the scrapes, stay on the
  old one. If that one then dies without closing, as when a firewall drops it, the heartbeats don't show it.
- **Fix:** upgrade the agent. One from after 4.11.0 logs `the proxy sent nothing in 1m 30s, not even a keepalive`, and
  connects again, once a stream has been quiet a minute longer than `proxy.internal.streamKeepAliveSecs`. It can't with
  that set to 0, or with a proxy from 4.6.0 or earlier. Until then, restart the agent.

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
  counts until it is evicted. Giving each team a separate `proxy.auth` identity also keeps one team's
  agents from using up another's room. See
  [Transport Filter](configuration/proxy.md#transport-filter).

### Another Agent Already Has This Connection { #shared-connection }

The proxy refuses an agent's registration, and the agent logs the reason and tries again:

``` { .text .pp-output title="The agent's log" }
Cannot connect to proxy at mesh.example.com:50051 using plaintext - RequestFailureException: registerAgent() - Another agent already has this connection, which a reverse proxy or service mesh shares among agents: set transportFilterDisabled on the proxy and its agents
```

- **Cause:** the proxy's [transport filter](configuration/proxy.md#transport-filter) is on, the default, so it serves
  one agent on a connection, and something between it and its agents puts several on one: Envoy, Caddy, an HTTP/2
  ingress, or a service mesh's sidecars. The proxy's log names both agents.
- **Fix:** set `proxy.transportFilterDisabled = true` on the proxy and `agent.transportFilterDisabled = true` on every
  agent that uses it, one that connects directly included, together, since the proxy refuses an agent whose setting
  differs. Or have what's in between pass TCP through, as a layer 4 load balancer does. In a service mesh, that can be a
  setting for the proxy's port.

An agent that is alone behind such a thing can log this once as it restarts, when it comes back before the proxy has seen
its last connection end. It gets in at its next try, 3 seconds later by default.

The proxy also refuses an agent whose calls come over several connections, as they do through nginx. The agent connects
again every few seconds, and its paths answer `404`. Behind an nginx that opens a connection for each call, the proxy
refuses the agent's registration:

``` { .text .pp-output title="The agent's log" }
Cannot connect to proxy at mesh.example.com:50051 using plaintext - RequestFailureException: registerAgent() - agentId 3446402293664822 does not match the connection's agentId (registerAgent)
```

Behind one that keeps its connections to the proxy open, as an nginx ingress does, the agent can register its paths, and
the proxy refuses its other calls:

``` { .text .pp-output title="The agent's log" }
readRequestsFromProxy(): PERMISSION_DENIED agentId 3446402293664822 does not match the connection's agentId (readRequestsFromProxy)
```

The fix is the same. The proxy counts each of these refusals in `proxy_binding_mismatches_total`.

## The Dashboard behind a Reverse Proxy Stays on `reconnecting…`

The page loads, but its live indicator never turns green, and Scrape now may say `Origin not allowed`. With a login,
the login form says it instead, and the page never loads.

- **Cause:** the reverse proxy doesn't pass the WebSocket handshake's `Upgrade` and `Connection` headers, or passes a
  `Host` header that doesn't match the browser's `Origin`, which the dashboard refuses. Or `allowedOrigins` lists the
  address with another scheme than the browser's, such as `https://` for a page opened over `http`.
- **Fix:** pass both headers, over HTTP/1.1, and the browser's `Host`, or list the dashboard's public address, with the
  scheme the browser uses, in `proxy.dashboard.allowedOrigins`; see
  [Behind a reverse proxy](dashboard-exposure.md#behind-a-reverse-proxy).

A dashboard with no room for another page looks the same, with a reverse proxy or without. The proxy's log then says
`Refused a dashboard page`: close a page, or raise `proxy.dashboard.maxSessions`, 50 by default.

## Still Stuck?

- Check what each metric means in [Monitoring](monitoring.md).
- Confirm an option's name in the [CLI Reference](cli-reference.md), and which setting wins: an option overrides an
  environment variable, which overrides the config file, which overrides the built-in default.
- File an issue at
  [github.com/pambrose/prometheus-proxy/issues](https://github.com/pambrose/prometheus-proxy/issues)
  with the proxy's and the agent's logs and the direct `curl -i` output.

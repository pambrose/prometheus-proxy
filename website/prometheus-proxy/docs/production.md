---
icon: lucide/clipboard-check
---

# Running in Production

This page gathers what a production deployment of Prometheus Proxy needs from the security, reliability, and tuning
settings documented elsewhere: first as a checklist, then section by section.

## Pre-Flight Checklist

What to have in place before the proxy and its agents carry production scrapes, grouped as the sections below
explain them. [`examples/proxy.conf`](examples.md#production-proxy-proxyconf) and
[`examples/agent.conf`](examples.md#production-agent-agentconf) set the proxy's side of it and the agent's, to start
from.

**Security**

- [ ] [TLS](security/tls.md) (ideally mutual) enabled on the gRPC channel, and
      [confirmed on](security/tls.md#confirm-its-on)
- [ ] [Agent token](security/index.md#agent-authentication-pre-shared-token) set
      ([per-agent identities](security/index.md#per-agent-identities-and-path-authorization) where teams share a
      proxy), or mutual TLS in place
- [ ] gRPC port reachable by agents; admin and dashboard ports **not** [publicly exposed](#security)

**Running**

- [ ] Proxy and agents run under a [supervisor](#running-as-a-service) that restarts them (systemd, Kubernetes,
      Docker's `--restart`, or `brew services`)
- [ ] A plan for [upgrades](upgrading.md): the proxy first, with a check before its restart and a way back
- [ ] [Liveness probes](kubernetes.md#health-probes-resources) on `/ping`; readiness on `/ping` (proxy) and
      `/healthcheck` (agent)
- [ ] An embedded agent's [`stopTimeout`](embedded-api.md#embeddedagentinfo) inside the platform's shutdown window,
      and an [`onFailure`](embedded-agent.md#starting-where-theres-a-proxy) handler where a failed start should be
      reported beyond the log

**High Availability**

- [ ] [Consolidated mode](advanced.md#consolidated-mode) where you need agent redundancy, with each agent scraping
      a separate instance

**Sizing & Tuning**

- [ ] `maxConcurrentClients` / timeouts [tuned](#sizing-tuning) for your targets
- [ ] [Content-size limits](configuration/proxy.md#content-size-limits) sized for your largest payload
- [ ] JVM heap [sized](#sizing-tuning) for peak decompressed payload × concurrency, and for
      [your paths](scaling.md#heap)

**Observability**

- [ ] [Metrics enabled](monitoring.md#enabling-metrics) and scraped by Prometheus
- [ ] [Grafana dashboards imported](grafana.md#importing) and [alert rules](grafana.md#alerting-rules) loaded
- [ ] [Admin endpoints](monitoring.md#admin-endpoints) enabled on the proxy and agents, which the health probes need
- [ ] The proxy's [dashboard](web-dashboard.md) enabled, behind a [login](web-dashboard.md#login) and on an
      [internal network](dashboard-exposure.md#exposure), so finding why a scrape fails
      [never needs a restart](#observability)

## Security

- **Encrypt the gRPC channel with TLS**, and prefer **mutual TLS** so the proxy authenticates
  agents and vice-versa. See [TLS Setup](security/tls.md).
- **Set an agent token** (`--agent_token` / `AGENT_TOKEN`) as a lightweight app-level control
  in addition to TLS. An empty token, with no per-agent identities or mutual TLS, leaves the agent port open and
  logs a startup warning.
- **Prefer per-agent identities over one shared token.** A shared token cannot tell agents
  apart, so any holder can register any path, and silently take it over, including one already
  served by another agent. Named identities under `proxy.auth` scope each agent to its path
  patterns, and one can be revoked without touching the others, though adding or revoking one takes a proxy
  restart, which reconnects every agent. See
  [Per-Agent Identities](security/index.md#per-agent-identities-and-path-authorization), including
  the incremental migration path from a shared token, and [Onboarding a Team](onboarding.md), which adds an identity
  with a check before the restart and the way back.
- **Segment the network** so only trusted agents can reach the gRPC port (`50051`).
- **Keep the scrape port (`8080`) to Prometheus.** It has no authentication, and whoever reaches it can have
  the agents scrape their targets with any query string and `Authorization` header. Bind it to a
  private address with `proxy.http.host` and firewall it. See
  [Scrape Port Access](security/index.md#scrape-port-access).
- **Do not expose the admin or dashboard ports publicly.** `/threaddump` and the other admin endpoints are operational
  tools, not public endpoints, so keep ports `8092` and `8093` on an internal network. The [dashboard](web-dashboard.md)
  port (`8094`) is unauthenticated too, until you set its [login](web-dashboard.md#login) with `DASHBOARD_PASSWORD`, and
  shows agent names, hostnames, and target URLs. It runs on a separate port precisely so it can be firewalled without
  cutting off the `/ping` and `/healthcheck` probes. Bind it to a private address with `proxy.dashboard.host`, and set a
  login, with TLS in front of it, where more people can reach the port than should read it.
- **Guard the dashboard against other sites.** If browsers that also load untrusted pages can reach it, set
  `proxy.dashboard.allowedHosts` to the names you use; without a login, a dashboard answers only to the proxy host's
  own names until you do. Behind a reverse proxy, list its public origin in
  `proxy.dashboard.allowedOrigins` and its address in `proxy.dashboard.trustedProxies`, so each user behind it has a
  limit on wrong logins ([Client Addresses](dashboard-exposure.md#client-addresses)). Unless a page of
  yours embeds the dashboard, set `proxy.dashboard.framingEnabled = false`, so no other site's page can frame it, and a
  security scan doesn't report the dashboard as missing an anti-clickjacking header; with `proxy.dashboard.screens`
  listed, the proxy's [screens page](screens-page.md#screens) still frames it, from the dashboard's origin.
  Each screen that page lists must allow framing, and keeps its login, which works in a frame only on the same
  site; for one login across them, put single sign-on in front of them all. See
  [Exposure](dashboard-exposure.md#exposure).
- **Set the login before turning on relayed agent dashboards.** With `proxy.dashboard.agentScreens` on, the same
  login guards every connected agent's relayed dashboard. On a proxy several teams share, see
  [The Dashboard on a Shared Proxy](security/index.md#the-dashboard-on-a-shared-proxy).
- When forwarding auth headers to targets, **require TLS** so credentials aren't sent in
  plaintext between proxy and agent. See
  [Auth Header Forwarding](security/index.md#auth-header-forwarding).

## Running as a Service

In production, run the proxy and agents under a supervisor that starts them at boot and restarts them if
they exit. `nohup` keeps a process running after you log out, but nothing restarts it, so don't rely on it
here.

The process's exit status tells the supervisor's restart policy whether to start it again:

| Status | What ended it |
|---|---|
| `1` | It couldn't start, for example because one of its ports is already taken ([The Proxy or Agent Exits at Startup](troubleshooting.md#the-proxy-or-agent-exits-at-startup)), or a fatal error stopped it while it ran. Its log has the reason. |
| `3` | [Its heap ran out](troubleshooting.md#out-of-memory), where the JVM runs with `-XX:+ExitOnOutOfMemoryError`, as in the Docker images, the Helm charts, the Homebrew formulas, and the systemd unit below. |
| `143` | `SIGTERM` stopped it, as a supervisor does. |

With no restart policy, it stays stopped, whatever ended it.

??? note "Through 4.11.0"

    A proxy or an agent that a fatal error stopped while it ran ended with status 0, which `on-failure` takes for a
    clean stop, and one whose heap ran out could go on running without serving anything. Before 4.3.0, a proxy whose
    port was taken kept running too.

- **Kubernetes** restarts a failed container and reschedules its pod. See [Kubernetes](kubernetes.md).
- **Docker** does it with `--restart unless-stopped`, or `restart: unless-stopped` in Compose. See
  [Running in the Background](docker.md#running-in-the-background).
- **Homebrew**'s `brew services start` runs it under launchd on macOS or systemd on Linux and starts it
  at login; `sudo brew services start` starts it at boot instead. See the
  [Quick Start](getting-started.md).
- **systemd**, for the JARs on a Linux host: a unit like this one for the proxy, installed as
  `/etc/systemd/system/prometheus-proxy.service`. It assumes the JAR is in `/opt/prometheus-proxy`, the
  config is in `/etc/prometheus-proxy`, and an unprivileged `prometheus` user exists (create it with
  `sudo useradd --system --no-create-home prometheus`):

    ```ini
    [Unit]
    Description=Prometheus Proxy
    Wants=network-online.target
    After=network-online.target

    [Service]
    User=prometheus
    # ExitOnOutOfMemoryError ends the JVM once its heap runs out, for systemd to start it again.
    ExecStart=/usr/bin/java -XX:+ExitOnOutOfMemoryError -jar /opt/prometheus-proxy/prometheus-proxy.jar --config /etc/prometheus-proxy/proxy.conf
    Restart=on-failure
    RestartSec=5
    # The JVM exits with 143 when systemd stops it with SIGTERM; count that as a clean stop.
    SuccessExitStatus=143

    [Install]
    WantedBy=multi-user.target
    ```

    For an agent, use `prometheus-agent.jar` and its config, `/etc/prometheus-agent/agent.conf`, and name the unit
    `prometheus-agent.service`.

    Start each config from its starter, [`examples/proxy.conf`](examples.md#production-proxy-proxyconf) and
    [`examples/agent.conf`](examples.md#production-agent-agentconf), each the settings the
    [Pre-Flight Checklist](#pre-flight-checklist) asks for, and edit it before you start its unit: the agent's needs
    its proxy and its endpoints.

    ```bash
    --8<-- "ConfigExamples.txt:starter-configs"
    ```

    Then:

    ```bash
    sudo systemctl daemon-reload
    sudo systemctl enable --now prometheus-proxy   # start now and at every boot
    systemctl status prometheus-proxy              # check that it is running
    journalctl -u prometheus-proxy -f              # follow its log
    sudo systemctl restart prometheus-proxy        # pick up an edited config
    sudo systemctl disable --now prometheus-proxy  # stop, and no longer start at boot
    ```

## High Availability

- For **proxy** redundancy, give the agent an ordered list of proxy endpoints. It uses the first that
  accepts it, and moves to the next on a failed connect or when a proxy rejects its registration (or,
  with `agent.discovery.enabled` off, every one of its static paths, for a cause that can't clear); when
  a registered connection drops it returns to the head of the list, so a recovered primary is picked up
  on the next reconnect without any manual step.

    ```hocon
    agent {
      proxy {
        endpoints = [ "proxy-a.example.com:50051", "proxy-b.example.com:50051" ]
      }
    }
    ```

    Equivalently `--proxy proxy-a.example.com:50051,proxy-b.example.com:50051`, or the same
    comma-separated value in `PROXY_HOSTNAME`.

    Only one connection is active at a time; the agent registers its paths on whichever proxy it is
    connected to. Point Prometheus at **both** proxies with identical target lists, as
    [Scraping an HA Pair](#scraping-an-ha-pair) below describes: it has a requirement that is easy to get
    wrong.

    Failing over is quick: a refused connection, or a name that doesn't resolve, moves the agent to the
    next endpoint, which it tries within `agent.internal.reconnectPauseSecs` (3 seconds by default). Two
    things can slow a switch:

    - An endpoint whose host is gone, rather than refusing connections, isn't known to be down until the
      connection attempt times out: after 10 seconds for each address of the host's name, or a third of
      `agent.grpc.unaryDeadlineSecs` (`--unary_deadline_secs`, 30 seconds by default) if that's less. A
      host that takes the connection and then says nothing, as a hung proxy's does, holds a plaintext
      agent for the whole deadline, unless its name has another address where a proxy answers, which a
      standalone agent tries after 250 ms. Lowering it shortens both waits, at the cost of patience with
      a slow proxy. An agent through 4.11.0 waits out the whole deadline for either.
    - The JVM remembers a failed name lookup for 10 seconds (`networkaddress.cache.negative.ttl`, set in
      the JDK's `java.security`). Where a proxy's name stops resolving while it is down, as a stopped
      container's does on a Docker network, an agent that looked the primary up during the outage skips
      it for up to 10 seconds after it returns. If the agent's connection to the standby drops in that
      window, as when the standby is taken down moments after the primary comes back, it skips the
      primary, waits out the time above on the departed standby, and only then reaches the primary.
      Give a recovered primary a few seconds before stopping the standby.

    All endpoints share one TLS configuration. The agent builds one TLS context and one authority
    override for the whole list, so its trust collection must hold every proxy's CA, and an
    `overrideAuthority` must be a name every proxy's certificate carries. Otherwise the agent starts, and
    its handshake with that proxy fails ([TLS Handshake Failures](troubleshooting.md#tls-handshake-failures)).

- For **agent** redundancy, use [consolidated mode](advanced.md#consolidated-mode), with each agent
  scraping a separate instance of the service: the proxy merges their answers into each scrape of the
  path, and keeps serving it, with the remaining agents' series, while one is down or its target hangs.
  Agents that scrape the same endpoint send every series once per agent, which Prometheus rejects as
  duplicates, logging an error on every scrape. A **rolling upgrade** of a standalone agent needs no
  consolidated mode: an agent redeployed with the same identity takes its paths over when it registers.
  An app that carries its agent, embedded or as a sidecar, can hand its path to the new version
  [before that version is ready](cloud-platforms.md#what-the-app-platform-must-give-it).

    An agent with many paths, far from its proxy, can make some targets **miss one scrape** as it takes
    them over from an agent that still runs. It answers scrapes only once the proxy has taken the last of
    its `pathConfigs`, and the proxy queues 50 scrapes for it meanwhile. The rest get a 503
    (`agent_backlog_full`). At a 40 ms round trip, that takes about 750 paths scraped every 15 seconds, or
    1,500 scraped every minute. There are two ways around it:

    - **List the paths in a [discovery file](configuration/agent.md#dynamic-target-discovery)**, not in
      `pathConfigs`. The agent registers those while it answers scrapes.
    - **Or raise `proxy.internal.scrapeRequestBacklogUnhealthySize`** on the proxy, 25 by default. The
      proxy queues twice that many scrapes for each agent, so 100 is enough for 1,000 paths scraped every
      15 seconds at that round trip. Registering them takes 2.5 seconds, and a scrape can wait that long
      in the queue. The proxy's `/healthcheck` also turns unhealthy at this setting, so a higher one tells
      you later that an agent has stopped answering, and each scrape that waits takes one of the
      `proxy.internal.maxInFlightScrapeRequests`, 1,000 by default, that all the agents share.

    Neither helps while no agent has the paths, as when an agent reconnects, or starts once the old one has
    stopped. Each path then answers 404 until the agent has registered it.

- For **health probes**, point Kubernetes liveness probes at `/ping`, and readiness probes at `/ping`
  on the proxy and `/healthcheck` on the agent. The proxy's `/healthcheck` measures load, so alert on it
  rather than take a busy proxy out of rotation. See [Kubernetes](kubernetes.md#health-probes-resources).

### Scraping an HA Pair

!!! warning "Use `static_config`, not `http_sd_config`"

    A standby proxy, one no agent is currently connected to, returns an **empty list** from its
    service-discovery endpoint. Under `http_sd_config` Prometheus treats that as "these targets no
    longer exist" and **deletes** them: no `up=0`, no failed scrape, no alert. The series simply stop,
    which is the one failure mode an HA pair is supposed to make impossible.

    With `static_config`, the standby returns `404` for a path it does not know, and Prometheus records
    `up=0` for that target, so losing the path on both proxies is a failed scrape you can alert on (below).

```yaml
scrape_configs:
  - job_name: proxied-metrics
    metrics_path: /my_app_metrics   # A path the agent registers
    static_configs:
      - targets: ["proxy-a.example.com:8080", "proxy-b.example.com:8080"]
    # One instance for the series, whichever proxy serves them; up keeps each proxy's own
    metric_relabel_configs:
      - source_labels: [instance]
        regex: proxy-[ab]\.example\.com:8080
        target_label: instance
        replacement: proxied-metrics
```

Give each path a separate job, so the alert below can tell them apart.

Both proxies are scraped every interval. The one with the agent connected returns the metrics; the other returns
`404` and shows as `up=0`, so an alert on each target's `up == 0` fires for the standby all the time. Alert on the job
instead, which fires only when neither proxy serves the path: `max by (job) (up{job="proxied-metrics"}) == 0`.

The series come from whichever proxy has the agent, so their `instance` label changes when the agent fails over.
The `metric_relabel_configs` above give them one `instance` either way, so each series carries on across a failover,
and leave `up`, which metric relabelling doesn't touch, with each proxy's. The `regex` names the two proxies, so an
`instance` that comes with the metrics, as a Pushgateway's do under `honor_labels: true`, stays as it is.

An app that carries its agent, embedded or as a sidecar, needs
[a label for each instance](cloud-platforms.md#a-label-for-each-instance) on its metrics too. Agents stay on the standby
until their connection to it ends, so once the primary is back, a new version's agent connects to the primary while the
old version's is still on the standby. Both proxies then serve the path, and without that label Prometheus mixes the
two versions' counters in one series.

#### With the Prometheus Operator

Don't scrape a pair's paths with each release's `ServiceMonitor` (the proxy chart's `serviceMonitor.paths`). The
Operator names a job after each proxy's Service, so an app's series change their `job`, `pod`, and `instance` at each
failover, and the alert above never fires. Give each path a `ScrapeConfig` instead, which makes the job above, here for
two releases of the proxy chart, `proxy-a` and `proxy-b`:

```yaml
--8<-- "KubernetesExamples.txt:ha-scrapeconfig"
```

- Without `jobName`, the job is named `scrapeConfig/monitoring/my-app`. Give each path's a different one.
- The `release` label must match your Prometheus's `scrapeConfigSelector`, as a `ServiceMonitor`'s matches its
  `serviceMonitorSelector`.
- The chart's `ServiceMonitor` still suits the proxies' own metrics (`serviceMonitor.enabled`, with no `paths`).

#### Alerting on an HA Pair

Two of the project's [alerting rules](grafana.md#alerting-rules) fire for a pair all the time. The standby has no
agents, which sets off `ProxyNoAgentsConnected`, and it answers every scrape with a `404`, which halves the rate
`ProxyScrapeSuccessRateLow` looks at. Delete the two from your copy of `grafana/alerts.yml`, and load these instead:

```yaml
--8<-- "HaPairAlerts.yml"
```

- **`ProxyNoAgentsConnected` needs the two proxies' metrics in one job.** Under the Prometheus Operator, each release's
  `ServiceMonitor` makes a separate job, so name the pair's there, as
  `sum(proxy_agent_map_size{job=~"proxy-[ab]-prometheus-proxy"}) == 0` does for the two releases above. Without the
  names, the agents of any other proxy this Prometheus scrapes would keep the alert from firing.
- **`ProxyScrapeSuccessRateLow` doesn't see a path neither proxy has.** The alert on a job's `up`
  [above](#scraping-an-ha-pair) does.
- **On the [proxy dashboard](monitoring.md#proxy-dashboard), pick the proxy that has the agents** in the **Instance**
  picker. With both, Scrape Success Rate and Total Errors count the standby's `404`s.

## Sizing & Tuning

[Scaling & Sizing](scaling.md) has what one proxy was measured carrying, and the heap and CPU to give yours. Start from
the defaults and adjust against the backlog and latency metrics:

| Parameter                                     | Default | When to change                                                        |
|:----------------------------------------------|:--------|:----------------------------------------------------------------------|
| `agent.http.maxConcurrentClients`             | 1       | Raise for many endpoints, slow targets, or slow DNS                   |
| `agent.scrapeTimeoutSecs`                     | 15      | Raise for slow targets                                                |
| `agent.chunkContentSizeKbs`                   | 32      | Raise for large payloads to cut chunk count                           |
| `agent.minGzipSizeBytes`                      | 512     | Lower to compress more aggressively                                   |
| `agent.http.maxContentLengthMBytes`           | 10      | Raise for large scrape bodies (guards agent heap)                     |
| `proxy.internal.maxZippedContentSizeMBytes`   | 5       | Raise for large payloads sent in chunks                               |
| `proxy.internal.maxUnzippedContentSizeMBytes` | 10      | Raise for large decompressed payloads, a consolidated path's together |
| `proxy.internal.maxAgentInactivitySecs`       | 60      | Tune stale-agent eviction window                                      |
| `proxy.dashboard.agentScreensMaxMBytes`       | 96      | Lower on a small heap (up to 1.6x it in heap)                         |

Size the JVM heap for the largest **decompressed** payload times the scrape concurrency. The
unzipped bodies in flight count against `proxy.internal.maxInFlightResultMBytes`, a quarter of the
heap by default, until each scrape is answered, and a scrape past it fails with a 503
`proxy_result_bytes_limit`, so raise the budget with the heap where it's set.

Watch a JVM agent's `agent_scrape_queue_wait_seconds` and `agent_scrape_backlog_size`: scrapes that wait for their turn
mean the agent can't keep up, so raise its `agent.http.maxConcurrentClients`. The proxy's queue wait and backlog don't
show it, and a Go or Rust agent has no metrics: see [A Busy Agent](monitoring.md#a-busy-agent) for what to look at.

### How Long an Address Is Kept { #address-cache }

The agent looks up a target's name when it scrapes it, and keeps the address for a while. When a target moves to another
address, the agent goes on scraping the old one until that time is up:

| Agent                                                     | How long an address is kept                                     |
|:----------------------------------------------------------|:----------------------------------------------------------------|
| Standalone, on a Docker network that you or Compose made  | 2 seconds for a name without a dot, such as `app`, 30 otherwise |
| Standalone, anywhere else, such as Kubernetes or a VM     | 30 seconds                                                      |
| Embedded in an app                                        | 30 seconds, unless the app sets it                              |

Docker gives a new container the lowest address that's free, so containers redeployed together can trade theirs. Until
the old addresses are forgotten, the agent serves one app's metrics on another's path, and nothing shows it. An agent
through 4.11.0 keeps every address for 30 seconds on a Docker network too.

So on a Docker network, name your targets this way:

- **A container** by a name without a dot, as most Compose services have. If yours has one, give it an alias without, as
  `aliases` under its network in Compose, or with `docker run --network-alias`.
- **A target outside Docker** by its full name, such as `db.example.com`. Docker asks the machine's DNS server for it,
  and for a short name, such as `db`, nearly every scrape would wait for the answer. With the full name, a scrape waits
  at most once every 30 seconds.

A few cases differ:

- If the agent scrapes a container's name while no container has it, as during a redeploy, the JVM remembers that for 10
  seconds, and the path's scrapes fail until then.
- An agent whose JVM looks up a name before the agent starts, as one with remote JMX on does, keeps an address for 30
  seconds on a Docker network too, and up to 60 for a name with a dot, unless you set the time.
- On a Docker network, an HTTPS target reached through an HTTP proxy given to the JVM, as with `-Dhttps.proxyHost`, has
  its address kept for 2 seconds whatever its name. If you have hundreds of them and a slow DNS server, set the time to
  30 seconds.

To set it, for every name, give the JVM these options, before `-jar` or in `JAVA_TOOL_OPTIONS`:

- `-Dsun.net.inetaddr.ttl=30`: how many seconds the JVM keeps an address. It's the one for targets.
- `-Dnetworkaddress.cache.ttl=30`: how many seconds gRPC keeps the proxy's address. gRPC asks the JVM for it, so a
  shorter time for the proxy takes both options.

If you set either one, or `networkaddress.cache.ttl` in the JDK's `java.security`, the agent changes neither, so on a
Docker network, what you don't set goes back to 30 seconds.

## Observability

- **Enable metrics** on proxy and agent and scrape their internal `/metrics`. See
  [Monitoring](monitoring.md#scraping-internal-metrics).
- **Import the dashboards and alert rules** from [Grafana & Alerting](grafana.md).
- Alert on success rate, P99 latency, agent count, and the agents' backlogs. `grafana/alerts.yml`, shown on
  that page, covers each. For a high-availability pair, two of its rules need
  [another form](#alerting-on-an-ha-pair).
- **Enable the [operational dashboard](web-dashboard.md)** (`--dashboard`) on an internal
  network, behind a [login](web-dashboard.md#login). Grafana tells you *that* a target is failing; the dashboard shows
  *why*: which agent backs the path, whether that agent is still connected, and how its recent scrapes
  went, even for a path whose agent has already gone. [Troubleshooting](troubleshooting.md#from-the-dashboard) starts
  from what it shows.
- **Turn these on before you need them.** The proxy reads its metrics, admin, and dashboard settings only as it starts,
  so turning one on during an incident restarts the proxy, which interrupts every team's scrapes
  ([What a Proxy Restart Interrupts](upgrading.md#what-a-proxy-restart-interrupts)).

## Logging

- Leave `requestLoggingEnabled` on if you want a log line for each scrape. Those lines are at **DEBUG**, so
  they won't flood INFO on a busy proxy. `--log_level debug` shows them among the proxy's other DEBUG lines. To add them
  alone, set their logger, `io.prometheus.proxy.RequestLog`, to DEBUG in a config named with
  `-Dlogback.configurationFile`.
- `logLevel` sets the level of the proxy's or the agent's own loggers, `io.prometheus`, with `trace` the most verbose;
  the legacy `"all"` level was removed and now fails fast at startup. At `info` or quieter it sets the libraries' level
  too, so `warn` quiets them with the rest, but a noisier level leaves them at `info`.
- gRPC's log lines come out through Logback with the rest, so a config named with
  `-Dlogback.configurationFile` sets their levels too, such as `<logger name="io.grpc.netty" level="WARN"/>` to
  quiet the INFO line and stack trace that a stray connection to the agent port logs. Start that config from
  [`logback/docker-logback.xml`](https://github.com/pambrose/prometheus-proxy/blob/master/logback/docker-logback.xml).
  Like the one in the JARs, it leaves out two gRPC warnings that come with a stack trace each time: a proxy's name that
  doesn't resolve, which the agent's own line says, and a message too large for the agent port, whose sender is told.
- **Keep secrets out of a library's DEBUG and TRACE.** At DEBUG, `io.grpc.netty` logs each call's headers, an agent's
  token among them, so a proxy logs every agent's; at TRACE, `io.ktor.client` logs a target's URL with the values in
  its query, such as an API key. Set those loggers that low only while you need them, on a log nobody else reads.
- To pick up edits to that file without a restart, set `scan="true"` on its `<configuration>` element, as
  `logback/docker-logback.xml` does; the config bundled in the JARs can't be watched.

## Shutdown

- A standalone proxy or agent shuts down cleanly on SIGTERM. **Embedded** agents register no
  shutdown hook: stop one with `EmbeddedAgentInfo.shutdown()` where the application
  stops its services. The Ktor plugin and the Spring Boot starter do this with the app. See
  [Embedded Agent](embedded-api.md#embeddedagentinfo).
- `shutdown()` blocks until the agent has stopped, up to the builder's `stopTimeout`, or, without
  one, 30 seconds, after which it throws. Set `stopTimeout` inside the window the platform gives a
  process between SIGTERM and killing it, such as Cloud Run's 10 seconds, so the rest of the app's
  shutdown isn't left waiting on the agent: once it's up, `shutdown()` returns, with a warning, and
  the agent goes on stopping on its own. The Ktor plugin and the Spring Boot starter take it as
  their `stop-timeout`, 30 seconds by default.
- The [Spring Boot Demo](spring-boot-demo.md#a-graceful-shutdown) stops its agent before Tomcat's graceful shutdown
  begins, and the [Plain Kotlin Demo](plain-kotlin-demo.md#scaling-in) finishes a worker's order on SIGTERM,
  then stops its agent.

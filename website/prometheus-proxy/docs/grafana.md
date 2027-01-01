---
icon: lucide/gauge
---

# Grafana & Alerting

Ready-to-import Grafana dashboards and Prometheus alerting rules built on the proxy and agent
metrics. For the full metric reference and what each panel watches, see
[Monitoring](monitoring.md).

!!! info "Prerequisite"

    The proxy's metrics must be enabled (`--metrics` / `METRICS_ENABLED=true`), and a Prometheus
    datasource must be scraping them and each agent's metrics, each agent in a separate job and through
    the proxy, at its `agent.metrics.proxyPath` (or a path to its metrics port). See
    [Scraping Internal Metrics](monitoring.md#scraping-internal-metrics).

## Dashboards

Two dashboards ship in the repository:

| File | Covers |
|:-----|:-------|
| [`grafana/prometheus-proxy.json`](https://github.com/pambrose/prometheus-proxy/blob/master/grafana/prometheus-proxy.json) | Proxy health, TLS certificate expiry, throughput, latency and queue wait, payload sizes, internal state, paths and agents against their limits, consolidated paths down to one agent, errors, agent disconnects and connection age, rejected agents and paths, dashboard logins, relayed agent dashboards' memory and those shown in part |
| [`grafana/prometheus-agents.json`](https://github.com/pambrose/prometheus-proxy/blob/master/grafana/prometheus-agents.json) | Agent health and versions, TLS certificate expiry, connections and failover, scrape activity and stuck in-process sources, paths and discovery, paths waiting and takeovers, skipped discovery entries, per-agent latency and queue wait, dashboard logins, the dashboard relay |

### Importing

In Grafana (10.0+): **Dashboards → Import**, then either upload the JSON file or paste the raw
contents. Then open the dashboard and pick your Prometheus datasource in its **Datasource**
drop-down; it starts on Grafana's default datasource:

```bash
# Proxy dashboard
curl -O https://raw.githubusercontent.com/pambrose/prometheus-proxy/4.11.0/grafana/prometheus-proxy.json

# Agents dashboard
curl -O https://raw.githubusercontent.com/pambrose/prometheus-proxy/4.11.0/grafana/prometheus-agents.json
```

What each dashboard section watches is described under
[Grafana Dashboards](monitoring.md#grafana-dashboards).

Each dashboard links, at the top, to every dashboard tagged `prometheus-proxy`, which both are, so each opens the
other; tag a dashboard of your own `prometheus-proxy` and both link to it.

!!! tip "Try them without importing"

    `make up` in the `demos/basics` directory of a clone of the repository starts Prometheus and Grafana with both
    dashboards and the alerting rules below already loaded, against a proxy, three agents, and a set of simulated
    services; `make down` removes it. See the [Basics Demo](basics-demo.md) page.

## Alerting Rules

The rules below ship as [`grafana/alerts.yml`](https://github.com/pambrose/prometheus-proxy/blob/master/grafana/alerts.yml)
in the repository: add that file to Prometheus' `rule_files`. The thresholds are starting points —
tune them to your environment. Each rule is grounded in a metric documented in
[Monitoring](monitoring.md), except `ProxyDown`, which uses Prometheus' `up` series and expects
the proxy's scrape job to be named `prometheus-proxy`.

`AgentConnectFailures` and `AgentDisconnected` are for an agent Prometheus scrapes directly. An agent scraped
through the proxy can't be scraped while it isn't connected, so neither rule sees it then: alert on its job's
`up{job="agent-cluster-a"} == 0` instead. That takes a job with `static_configs`: a path found through service
discovery has [no `up` at all](service-discovery.md#when-a-paths-agent-goes-away) once its agent has gone.
`ProxyTlsCertExpiringSoon` and `AgentTlsCertExpiringSoon` warn 14 days before a certificate the proxy or an agent uses
expires, while the agent can still connect.
`ProxyIdentityNearPathLimit`, `ProxyAgentNearPathLimit`, and `ProxyIdentityNearAgentLimit` warn once an identity's
paths, the busiest agent's paths, or an identity's agents pass 80% of their
[limit](configuration/proxy.md#internal-settings), before the proxy refuses any; a limit of 0, none, never warns.
`ProxyIdentityNearPathBudget` and `ProxyNearPathBudget` warn once an identity's paths, or every path, hold 80% of
their [budget](configuration/proxy.md#internal-settings) of memory.
`AgentPathsWaiting` warns once an agent's path has waited 10 minutes to register, taken over by another agent or
retrying, naming the reason, and `AgentDiscoverySkippedEntries` once an agent's discovery file has kept an entry it
skips for 5.

The security rules warn on what a stock agent and an honest viewer never do, with a few exceptions.
`ProxyBindingMismatches` and `ProxyAgentScreensRefusals` warn at the first call that names another agent or identity, or
the first relayed dashboard refused for a reason no reconnect gives. The exceptions: behind a reverse proxy or ingress
that spreads an agent's calls over several connections, such as nginx, every agent is refused until the
[transport filter is off](troubleshooting.md#shared-connection). With `proxy.grpc.maxConnectionAgeSecs` set, an older
agent has a call refused now and then, until you upgrade it ([Monitoring](monitoring.md#counters) gives the versions).
And with agent auth off, a stock agent that reconnects before the proxy has dropped the connection it lost has its
launch counted once as `connected` while it waits for the old connection to go.
`ProxyTlsHandshakeFailures` warns on a client that spoke plaintext to a TLS agent
port or a certificate one side refused, leaving out the closed and timed-out handshakes that TCP health checks and port
scans make, and `ProxyAgentConnectRefusals` on an agent refused for its identity's agent limit, a
`transportFilterDisabled` that differs from the proxy's, or a connection another agent has.
`ProxyDashboardLoginFailures` and `AgentDashboardLoginFailures` warn past 10 wrong logins in 15 minutes,
`ProxyDashboardLoginsBlocked` and `AgentDashboardLoginsBlocked` on any login refused for too many wrong ones, and
`ProxyDashboardRefusals` and `AgentDashboardRefusals` on requests refused for their Origin or Host for 15 minutes.

```yaml
--8<-- "grafana/alerts.yml"
```

!!! tip "Detecting restarts"

    `proxy_start_time_seconds` and `agent_start_time_seconds` carry a `launch_id` that each proxy
    or agent instance gets when it starts; a change in `launch_id` (or a sudden reset of
    `*_start_time_seconds`) flags a restart on a dashboard or alert. `proxy_build_info` carries the same
    `launch_id` and the proxy's `version`, so an upgrade shows as a new version on the proxy dashboard's Version
    stat, and `agent_build_info` each agent's on the agents dashboard's Versions table.

## Next Steps { #see-also }

- [Monitoring](monitoring.md) — full metric reference and PromQL examples
- [Running in Production](production.md) — where alerting fits in the operational checklist
- [Troubleshooting](troubleshooting.md) — mapping an alerting `type` back to a root cause

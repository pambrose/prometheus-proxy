---
icon: lucide/telescope
---

# Prometheus Service Discovery

The proxy serves [Prometheus HTTP service discovery](https://prometheus.io/docs/prometheus/latest/http_sd/), so
Prometheus finds each path as an agent registers it, with no change to its config. This is the proxy's side of
discovery; on the agent's side, [Dynamic Target Discovery](configuration/agent.md#dynamic-target-discovery) picks up
the targets an agent scrapes from a file it watches. In the [Basics Demo](basics-demo.md#what-this-demo-shows),
Prometheus finds every service this way, and in the [Plain Kotlin Demo](plain-kotlin-demo.md#scaling-out-and-in), it
finds new workers' paths as the demo scales out.

## Enabling Service Discovery

=== "Config file"

    ```hocon
    --8<-- "ServiceDiscoveryExamples.txt:sd-enable-config"
    ```

=== "Command line"

    ```bash
    --8<-- "ServiceDiscoveryExamples.txt:sd-enable-cli"
    ```

=== "Environment"

    ```text
    --8<-- "ServiceDiscoveryExamples.txt:sd-env-vars"
    ```

## Discovery Endpoint

Once enabled, the proxy exposes a JSON endpoint at the configured path (default: `/discovery`).

Query it with:

```bash
curl -s http://proxy-host.example.com:8080/discovery | jq '.'
```

### Response Format

The endpoint returns a JSON array in the format expected by Prometheus HTTP SD:

```json
--8<-- "ServiceDiscoveryExamples.txt:sd-json-response"
```

Each entry contains:

| Field                     | Description                                                       |
|:--------------------------|:------------------------------------------------------------------|
| `targets`                 | The proxy's address, `host:port`, from `targetPrefix`             |
| `labels.__metrics_path__` | The path to scrape on the proxy, after any path in `targetPrefix` |
| `labels.__scheme__`       | The scheme, when `targetPrefix` is a URL                          |
| `labels.agentName`        | Name(s) of agent(s) serving this path, sorted                     |
| `labels.hostName`         | Their hostname(s), in the same order                              |
| `labels.*`                | Custom labels from agent `pathConfigs`                            |

## Prometheus Configuration

Configure Prometheus to use HTTP service discovery:

```yaml
--8<-- "ServiceDiscoveryExamples.txt:sd-prometheus-config"
```

The `refresh_interval` controls how often Prometheus queries the discovery endpoint for changes.

Keep the `relabel_configs`. Every target has the proxy's address, and Prometheus drops `__metrics_path__` once
relabeling is done, so the path is lost unless a label holds it. Without one, two paths of the same agent get the same
labels, unless the agent gives them [labels](#labels) that differ. Prometheus then writes both to one series, with no
error: its values, `up` among them, jump from one path's to the other's, and rates and alerts on them are wrong.

!!! tip "Dynamic target management"

    With service discovery enabled, you don't need to update `prometheus.yml` when agents
    register new paths. Prometheus automatically picks up new targets on the next
    refresh interval.

### Paths Several Agents Serve

On a [consolidated](advanced.md#consolidated-mode) path, `agentName` and `hostName` name every agent that serves it, as
in `agent-01, agent-02`. They change when one joins or leaves, and when Prometheus refreshes its targets while one
restarts. Prometheus then starts new series for the whole path, the other agents' included. To keep the same series,
drop the two labels in such paths' job:

```yaml
--8<-- "ServiceDiscoveryExamples.txt:sd-consolidated-relabel"
```

The two are dropped from every path of the job. They never told a consolidated path's agents apart, since each of its
series names them all: for that, the metrics need
[a label that differs for each instance](cloud-platforms.md#a-label-for-each-instance).

### When a Path's Agent Goes Away

The proxy lists a path only while an agent serves it. Once the path's last agent has gone, Prometheus deletes the target
at its next refresh, and the path's `up` is then missing, not 0. So an alert on `up == 0` can miss a dead agent: it sees
only the scrapes that failed before that refresh. Alert on a path that isn't up instead, which covers both:

```yaml
--8<-- "ServiceDiscoveryExamples.txt:sd-path-down-alert"
```

The `metrics_path` label holds the path with its leading slash, after any path in the
[target prefix](#target-prefix). With any other value there, the alert fires all the time.

Or give the path a job with `static_configs`, as the [Quick Start](getting-started.md#configure-prometheus) does, whose
target stays, with `up` at 0, while no agent serves it.

A refresh that comes while an agent restarts deletes its targets too, until the next refresh, which leaves a hole in
their series with no failed scrape. A shorter `refresh_interval` makes the hole shorter, but deletes a dead agent's
targets sooner. While the proxy itself is down, Prometheus keeps the targets it has, with `up` at 0.

## Target Prefix

The `targetPrefix` setting is the address Prometheus scrapes the advertised paths at: the
external `host:port` of your proxy, as Prometheus reaches it. The default is `localhost:8080`.

```hocon
proxy.service.discovery.targetPrefix = "proxy.example.com:8080"
```

It can also be an `http` or `https` URL, such as `https://proxy.example.com/prometheus/`.
Prometheus doesn't accept a URL as a target, so the proxy splits it: the host and port become
the target, the scheme becomes each target's `__scheme__` label, and any path goes in front of
`__metrics_path__`, decoded, since Prometheus percent-encodes `__metrics_path__` as it scrapes. The
host can be a name with an underscore, as a Compose service's often is. A value that is neither,
or that has user info, a query, a fragment, a port outside 1-65535, or an encoded `/` (`%2F`) in
its path, which Prometheus would send as a `/`, fails the proxy's startup when service discovery
is enabled.

## Labels

Labels configured in agent `pathConfigs` are included in the service discovery response.
Prometheus can use these for relabeling, filtering, or target grouping:

```hocon
agent.pathConfigs: [
  {
    name: "Production API"
    path: prod_api_metrics
    labels: "{\"env\": \"production\", \"team\": \"backend\", \"service\": \"api\"}"
    url: "http://api.internal:9100/metrics"
  }
]
```

The labels appear in the discovery response and can be used in Prometheus relabeling rules.
They must be a JSON object whose keys are label names that every Prometheus version accepts
(`[a-zA-Z_][a-zA-Z0-9_]*`) and whose values are strings. Prometheus decodes the labels as a map
of string to string, and one entry that isn't fails its whole discovery response, so the proxy
leaves such entries out. The proxy logs a warning naming them when the path registers, and the
agent logs one at startup for a `pathConfigs` entry. The path itself still registers. A path with more
than `proxy.internal.maxLabelsPerPath` labels (64), or labels larger than `maxLabelsSizeBytes` (8 KiB), is
refused instead (see [Internal Settings](configuration/proxy.md#internal-settings)).

A path can't be the discovery path (with service discovery on), `favicon.ico`, or the Blitz
verification path (`proxy.internal.blitz.path`, with `proxy.internal.blitz.enabled` on: the file the
Blitz service fetches to verify you own the site): the proxy serves those itself, so it refuses to
register them.

!!! note "Reserved label keys"

    The proxy computes `__metrics_path__`, `agentName`, and `hostName` itself, and it also drops every
    agent-supplied label whose key starts with `__`. In HTTP service discovery a target's labels override
    the scrape config's `__scheme__`, `__scrape_interval__`, `__scrape_timeout__`, and `__param_*`, so
    these would let an agent change how Prometheus scrapes it. The proxy logs a warning naming the dropped
    keys when the path registers.

    Agent labels can set `job` and `instance` by default. When agents run under separate
    [per-agent identities](security/index.md#per-agent-identities-and-path-authorization), set
    `proxy.service.discovery.reserveJobAndInstanceLabels = true` so one team's agent can't label its
    targets as another team's job or instance.

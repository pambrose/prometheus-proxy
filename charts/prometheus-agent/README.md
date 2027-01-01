# prometheus-agent Helm Chart

Deploys a Prometheus Proxy agent: it runs inside a firewall next to the services it scrapes, opens an outbound gRPC
connection to the proxy (see the [prometheus-proxy chart](../prometheus-proxy)), and answers the scrapes the proxy
forwards for the paths it registers. The cluster it runs in needs only egress to the proxy's gRPC port.

```bash
cat > agent-values.yaml <<'EOF'
proxy:
  hostname: proxy.example.com:50051
config: |
  agent {
    pathConfigs: [
      { name: "My app", path: my_app_metrics, url: "http://my-app.default.svc.cluster.local:8080/metrics" }
    ]
  }
EOF
helm install prometheus-agent ./charts/prometheus-agent --namespace monitoring --create-namespace -f agent-values.yaml
```

`proxy.hostname` is required. A comma-separated list of proxies is tried in order, for failover.

Each `url` has to reach one instance of the app, so name a Service, as here, only for an app with one pod. A Service
sends each scrape to any one of its pods, and Prometheus stores their counters as one series, whose rates come out far
too high. For an app with more, see
[Scraping an App with Several Pods](https://prometheus-proxy.com/kubernetes/#scraping-an-app-with-several-pods).

## Changing Targets without a Restart

Changing `config` restarts the agent, which interrupts every path it serves. With discovery, the targets live in a
separate ConfigMap, which the agent re-reads in place:

```yaml
discovery:
  enabled: true
  targets: |
    paths = [
      { name = "app1", path = "app1_metrics", url = "http://app1.default.svc.cluster.local:9090/metrics" }
    ]
```

To add or remove a target, change `discovery.targets` in your values file and run `helm upgrade` with it:

```bash
helm upgrade prometheus-agent ./charts/prometheus-agent --namespace monitoring -f agent-values.yaml
```

The agent's pod stays, and the agent picks up the change within `discovery.reconcileIntervalSecs`, after the kubelet
updates the mounted file. Don't edit the ConfigMap the chart makes, `prometheus-agent-discovery`: it's part of the
release, so the next upgrade, for whatever reason, puts back the list in the values, and nothing says that the targets
you added are gone. With Helm 4 and a release it installed, the upgrade fails on the edit instead.

To edit the list in place, or have something else write it, keep it in a ConfigMap you make yourself, under a
`targets.conf` key, and name it in `discovery.existingConfigMap`. An upgrade leaves that one alone.

## More Than One Replica

> [!WARNING]
> Keep `replicaCount` at 1. Every replica runs the same `config`, so each one registers the same paths and scrapes the
> same targets. With `agent.consolidated = true`, the proxy sends each scrape to every replica and joins their answers,
> so Prometheus gets every series once per replica. It keeps the first sample of each and drops the others, logging
> `Error on ingesting samples with different value but same timestamp` for each target on every scrape and counting
> them in `prometheus_target_scrapes_sample_duplicate_timestamp_total`, while `up` stays 1. Without consolidated mode,
> the replica that registered last serves every path and the others sit idle.

Consolidated mode suits agents whose answers differ, such as separate releases that each scrape a different instance of
a service whose series carry an instance label.

## When the Agent's Node Is Lost

Kubernetes restarts an agent that fails, and its paths are back within seconds. When the agent's node is lost, they're
gone for almost six minutes: Kubernetes takes about 50 seconds to notice, and leaves the pod there for five minutes
more. These tolerations cut the five minutes to 30 seconds, and the paths were back after 81:

```yaml
tolerations:
  - { key: node.kubernetes.io/unreachable, operator: Exists, effect: NoExecute, tolerationSeconds: 30 }
  - { key: node.kubernetes.io/not-ready, operator: Exists, effect: NoExecute, tolerationSeconds: 30 }
```

A second replica on another node took 69 seconds, little better. It needs a pod anti-affinity (`affinity`), and
`agent.consolidated` has to stay off, or Prometheus gets every series twice.

## The Agent's Dashboard

The agent's direct dashboard (`dashboard.enabled`), on the agent's port, shows what the proxy's can't: whether the
agent is connected, and if not, the last error from each proxy endpoint; every path, with the proxy's reason for
refusing one; each path's recent scrapes; and what has happened to the agent. Without it, a proxy with
`proxy.dashboard.agentScreens` on still shows the agent's relayed dashboard, through the agent's gRPC connection, but
only while the agent is connected. The direct one listens on the pod's loopback (`dashboard.host`, `127.0.0.1`), so you
reach it with `kubectl port-forward`, which connects there, and no other pod in the cluster can. Its port isn't on the
Service either:

```bash
helm upgrade prometheus-agent ./charts/prometheus-agent --namespace monitoring --reuse-values \
  --set dashboard.enabled=true
kubectl -n monitoring port-forward deploy/prometheus-agent 8095
```

Then open <http://localhost:8095/dashboard>. To have it ask for a login as well, put a password in a Secret and name it
in `dashboard.login.existingSecret`; the username is `admin` unless you set `dashboard.login.username`:

```bash
kubectl -n monitoring create secret generic prometheus-agent-dashboard --from-literal=password='<a long password>'
helm upgrade prometheus-agent ./charts/prometheus-agent --namespace monitoring --reuse-values \
  --set dashboard.enabled=true --set dashboard.login.existingSecret=prometheus-agent-dashboard
```

Create this Secret with `--from-literal`, not from a file that ends in a newline: the agent refuses a password with a
control character in it. The agent token's Secret (`agentToken.existingSecret`) can come from such a file, since the
agent and the proxy drop the line break at a token's end. Through 4.11.0, neither does.

The dashboard serves plain HTTP, so the password is protected only by the port-forward's tunnel.

To publish the dashboard through a Service of your own instead, set `dashboard.host` to `0.0.0.0`, and require a
login. Any pod in the cluster can then open the dashboard at the pod's address, and the password crosses the pod
network in plain HTTP.

## Keeping the Ports to Prometheus

Any pod in the cluster can reach the agent's metrics and admin ports, whose `/threaddump` shows the agent's threads.
Where the cluster's network plugin enforces NetworkPolicies, `networkPolicy.enabled` admits them only from
`networkPolicy.scrapers`, and from no pod with none listed:

```yaml
networkPolicy:
  enabled: true
  scrapers:
    - namespaceSelector: { matchLabels: { kubernetes.io/metadata.name: monitoring } }
      podSelector: { matchLabels: { app.kubernetes.io/name: prometheus } }
```

The kubelet's probes and `kubectl port-forward` still reach the pod, and the agent's own connections, to the proxy and
its targets, are left alone.

## Values

| Value                                    | Default                                    | Description                                                                        |
|------------------------------------------|--------------------------------------------|------------------------------------------------------------------------------------|
| `image.repository` / `image.tag`         | `pambrose/prometheus-agent`                | The image; the tag defaults to the chart's `appVersion`                            |
| `proxy.hostname`                         | (required)                                 | The proxy's gRPC address, `host:port` (`PROXY_HOSTNAME`)                           |
| `config`                                 | an empty `pathConfigs`                     | Agent configuration in HOCON, mounted as `AGENT_CONFIG`                            |
| `existingConfigMap`                      | `""`                                       | A ConfigMap with an `agent.conf` key, instead of `config`                          |
| `existingSecret`                         | `""`                                       | A Secret with an `agent.conf` key, instead of either; for credentials in URLs      |
| `replicaCount`                           | `1`                                        | Keep it at 1: see [More than one replica](#more-than-one-replica)                  |
| `discovery.enabled`                      | `false`                                    | Re-read a paths list from a separate ConfigMap                                     |
| `discovery.targets`                      | `""`                                       | The paths list in HOCON                                                            |
| `discovery.existingConfigMap`            | `""`                                       | A ConfigMap with a `targets.conf` key, instead of `targets`                        |
| `discovery.reconcileIntervalSecs`        | `30`                                       | How often the list is re-read                                                      |
| `agentToken.existingSecret`              | `""`                                       | Secret holding the shared agent token (`AGENT_TOKEN`)                              |
| `tls.secretName`                         | `""`                                       | Secret mounted at `/app/certs`; `tls.caFile` (default `ca.pem`) verifies the proxy |
| `tls.certFile` / `tls.keyFile`           | `""`                                       | A client certificate and its key in that Secret, for mutual TLS; both or neither   |
| `tls.overrideAuthority`                  | `""`                                       | The name to verify the proxy's certificate against                                 |
| `admin.enabled` / `admin.port`           | `true` / `8093`                            | `/ping` and `/healthcheck`, used by the probes                                     |
| `metrics.enabled` / `metrics.port`       | `true` / `8083`                            | The agent's own metrics                                                            |
| `dashboard.enabled` / `dashboard.port`   | `false` / `8095`                           | The agent's direct dashboard; not on the Service, so use `port-forward`            |
| `dashboard.host`                         | `127.0.0.1`                                | Its listen address (`DASHBOARD_HOST`); the pod's loopback keeps it local           |
| `dashboard.login.existingSecret`         | `""`                                       | Secret holding the dashboard's password (`DASHBOARD_PASSWORD`), at `key`           |
| `dashboard.login.username`               | `admin`                                    | The username the dashboard's login takes (`DASHBOARD_USERNAME`)                    |
| `service.enabled`                        | `true`                                     | A Service for the metrics port                                                     |
| `networkPolicy.enabled`                  | `false`                                    | A NetworkPolicy that admits each port only from the peers listed for it            |
| `networkPolicy.scrapers` / `dashboard`   | `[]`                                       | The peers the metrics and admin ports, and a published dashboard, admit            |
| `serviceMonitor.enabled`                 | `false`                                    | A Prometheus Operator ServiceMonitor for the agent's own metrics                   |
| `javaToolOptions`                        | `-XX:MaxRAMPercentage=50.0`                | `JAVA_TOOL_OPTIONS`; the heap is half the memory limit, as the JVM needs more      |
| `extraArgs` / `env` / `envFrom`          | `[]`                                       | Extra command-line arguments and environment variables                             |
| `resources`                              | 100m / 256Mi, limit 768Mi                  | Container resources                                                                |
| `podSecurityContext` / `securityContext` | non-root (1001), read-only root filesystem | `/tmp` is an emptyDir                                                              |
| `automountServiceAccountToken`           | `false`                                    | Mount the ServiceAccount's token in the pod; the agent never uses it               |

`values.yaml` documents the rest (probes, pod labels and annotations, scheduling, extra volumes).

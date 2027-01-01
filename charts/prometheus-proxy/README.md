# prometheus-proxy Helm Chart

Deploys the Prometheus Proxy server: Prometheus scrapes it, and it forwards each scrape to the agent that registered
the path, over the gRPC connection that agent opened from inside its firewall. Install the
[prometheus-agent chart](../prometheus-agent) next to the services you want scraped.

```bash
helm install prometheus-proxy ./charts/prometheus-proxy --namespace monitoring --create-namespace
```

Agents inside the cluster connect to `prometheus-proxy.monitoring.svc:50051`. For agents outside it, set
`agentService.enabled=true` to add a LoadBalancer Service for the gRPC port. Prometheus scrapes each path an agent
registers at `http://prometheus-proxy.monitoring.svc:8080/<path>`, or through a ServiceMonitor:

```bash
helm install prometheus-proxy ./charts/prometheus-proxy --namespace monitoring \
  --set serviceMonitor.enabled=true --set 'serviceMonitor.paths={my_app_metrics}'
```

The ServiceMonitor adds each path to its series as a `metrics_path` label, such as `/my_app_metrics`. Prometheus scrapes
every path at the same address, so without that label the series of two paths, `up` included, would be one.

The chart runs one proxy per release: agents register their paths with the proxy they connect to, so a second replica
behind the same Service would answer scrapes for paths it doesn't hold. For high availability, install a second
release and give the agents both proxies (a comma-separated `proxy.hostname` in the agent chart). Scrape the pair's
paths with a `ScrapeConfig` for each, not with `serviceMonitor.paths`, which would give an app new series at each
failover: see [With the Prometheus Operator](https://prometheus-proxy.com/production/#with-the-prometheus-operator).

## Memory

The JVM needs memory beyond its heap, about 250 MiB with the chart's 384 MiB heap, so `javaToolOptions` gives the heap
half of the container's memory limit, 768Mi. With a larger share, the pod is killed (`OOMKilled`) once its heap has
filled. For more than 30,000 paths, or for large bodies, set `resources.limits.memory` to twice the heap that
[Scaling & Sizing](https://prometheus-proxy.com/scaling/#heap) says they need. For a limit below 512Mi, lower
`resources.requests.memory` too, since Kubernetes refuses a request above the limit.

## Securing the Agent Port

Without credentials, any process that can reach the gRPC port can register as an agent. Use one or more of:

- `agentToken.existingSecret`: a shared token, from a Secret you create (key `token`, or set `agentToken.key`)
- `tls.secretName` (with `cert.pem` and `key.pem`), plus `tls.caFile`, a file in the same Secret, to require client
  certificates (mutual TLS); the chart doesn't render with `tls.caFile` alone
- per-agent identities, as `proxy.auth` in the config

The chart renders `config` into a ConfigMap, which anyone who can read ConfigMaps in the namespace can read, so keep
`proxy.auth` tokens out of it. Either substitute each token from an environment variable set from a Secret:

```yaml
config: |
  proxy {
    auth = [
      { name = "team-a", token = ${TEAM_A_TOKEN}, paths = ["team_a_*"] }
    ]
  }
env:
  - name: TEAM_A_TOKEN
    valueFrom: { secretKeyRef: { name: proxy-auth-tokens, key: team-a } }
```

or put the whole config, under a `proxy.conf` key, in a Secret you name in `existingSecret`.

A token's Secret can come from a file that ends in a newline, since the proxy and the agent drop the line break at a
token's end. Through 4.11.0, neither does.

See the [security guide](https://prometheus-proxy.com/security/).

## In a Service Mesh

In an Istio or Linkerd mesh, the proxy's pod gets a sidecar that handles the agent port as HTTP/2, and sends several
agents' calls to the proxy over one connection. The proxy takes each connection for one agent, so paths go down once a
second agent connects. In Istio, with TLS on the agent port (`tls.secretName`), no agent connects at all, since the
sidecar can't read the calls. Have the mesh pass each agent's connection through instead.

In Istio, set the port's `appProtocol`, which the chart gives both of its Services:

```yaml
agentAppProtocol: tcp
```

In Linkerd, mark the port opaque on the proxy's pod, since `agentAppProtocol` helps only the agents inside the mesh:

```yaml
podAnnotations:
  config.linkerd.io/opaque-ports: "50051"
```

Where agents come through a gateway that routes gRPC to the Service, such as Istio's or Traefik's, leave
`agentAppProtocol` unset, since no agent connects through one with `tcp`. Turn the
[transport filter](https://prometheus-proxy.com/configuration/proxy/#transport-filter) off instead, on the proxy and on
every one of its agents, whichever chart, config, or program runs them:

```yaml
# In the values of this chart, and of the agents' charts
extraArgs: [ --tf-disabled ]
```

That works in any mesh, but in Istio only without TLS on the agent port. With the filter off, give each agent a
`proxy.auth` token of its own ([Securing the Agent Port](#securing-the-agent-port)), since the proxy can't otherwise
[tell the agents apart](https://prometheus-proxy.com/security/#isolation-between-agents).

## Keeping Each Port to Its Clients

The Service is a ClusterIP, so the ports stay inside the cluster, but any pod in it can reach them: scrape the agents'
paths, try to register as an agent, or read `/threaddump` on the admin port. Where the cluster's network plugin enforces
NetworkPolicies, `networkPolicy.enabled` admits each port only from the peers listed for it, and a port with none listed
from no pod:

```yaml
networkPolicy:
  enabled: true
  # The HTTP port, which Prometheus scrapes
  prometheus:
    - namespaceSelector: { matchLabels: { kubernetes.io/metadata.name: monitoring } }
      podSelector: { matchLabels: { app.kubernetes.io/name: prometheus } }
  # The gRPC port
  agents:
    - namespaceSelector: { matchLabels: { prometheus-agent: "true" } }
  # The metrics and admin ports
  scrapers:
    - namespaceSelector: { matchLabels: { kubernetes.io/metadata.name: monitoring } }
```

The kubelet's probes, from the pod's own node, and `kubectl port-forward` still reach the pod. For agents outside the
cluster, limit `agentService` with its `loadBalancerSourceRanges`: which address an `ipBlock` sees for them, the
agent's, a node's, or the load balancer's, depends on the network plugin and the load balancer.

## The Dashboard's Login

The dashboard (`dashboard.enabled`) listens on the pod's loopback (`dashboard.host`, `127.0.0.1`), so you reach it with
`kubectl port-forward`, which connects there, and no other pod in the cluster can. Its port isn't on the Service
either. To have it ask for a login as well, put a password in a Secret and name it in `dashboard.login.existingSecret`;
the username is `admin` unless you set `dashboard.login.username`:

```bash
kubectl -n monitoring create secret generic prometheus-proxy-dashboard --from-literal=password='<a long password>'
helm upgrade prometheus-proxy ./charts/prometheus-proxy --namespace monitoring --reuse-values \
  --set dashboard.enabled=true --set dashboard.login.existingSecret=prometheus-proxy-dashboard
```

Create this Secret with `--from-literal`, not from a file that ends in a newline: unlike a token's, a password's newline
isn't dropped, and the proxy refuses a password with a control character in it. The dashboard serves plain HTTP, so the
password is protected only by the port-forward's tunnel.

To publish the dashboard through a Service or an Ingress of your own instead, set `dashboard.host` to `0.0.0.0`, and
require a login. Any pod in the cluster can then open the dashboard at the pod's address, and the password crosses the
pod network in plain HTTP, behind whatever TLS the Ingress terminates.

## Values

| Value                                    | Default                                    | Description                                                              |
|------------------------------------------|--------------------------------------------|--------------------------------------------------------------------------|
| `image.repository` / `image.tag`         | `pambrose/prometheus-proxy`                | The image; the tag defaults to the chart's `appVersion`                  |
| `httpPort` / `agentPort`                 | `8080` / `50051`                           | The port Prometheus scrapes, and the gRPC port agents connect to         |
| `agentAppProtocol`                       | `""`                                       | The agent port's `appProtocol`; `tcp` for [Istio](#in-a-service-mesh)    |
| `config`                                 | `""`                                       | Proxy configuration in HOCON, mounted as `PROXY_CONFIG`                  |
| `existingConfigMap`                      | `""`                                       | A ConfigMap with a `proxy.conf` key, instead of `config`                 |
| `existingSecret`                         | `""`                                       | A Secret with a `proxy.conf` key, instead of either; for `proxy.auth`    |
| `agentToken.existingSecret`              | `""`                                       | Secret holding the shared agent token (`AGENT_TOKEN`)                    |
| `tls.secretName`                         | `""`                                       | Secret with the gRPC port's certificate and key, mounted at `/app/certs` |
| `tls.caFile`                             | `""`                                       | CA in that Secret, so `tls.secretName` too; requires client certificates |
| `admin.enabled` / `admin.port`           | `true` / `8092`                            | `/ping`, used by the probes, and `/healthcheck`; not on the Service      |
| `metrics.enabled` / `metrics.port`       | `true` / `8082`                            | The proxy's own metrics, on the Service                                  |
| `dashboard.enabled` / `dashboard.port`   | `false` / `8094`                           | The operational dashboard; not on the Service, so use `port-forward`     |
| `dashboard.host`                         | `127.0.0.1`                                | Its listen address (`DASHBOARD_HOST`); the pod's loopback keeps it local |
| `dashboard.login.existingSecret`         | `""`                                       | Secret holding the dashboard's password (`DASHBOARD_PASSWORD`), at `key` |
| `dashboard.login.username`               | `admin`                                    | The username the dashboard's login takes (`DASHBOARD_USERNAME`)          |
| `service.type`                           | `ClusterIP`                                | The main Service: HTTP, gRPC, and metrics ports                          |
| `agentService.enabled`                   | `false`                                    | A second Service, gRPC only, for agents outside the cluster              |
| `networkPolicy.enabled`                  | `false`                                    | A NetworkPolicy that admits each port only from the peers listed for it  |
| `networkPolicy.prometheus` / `agents`    | `[]`                                       | The peers the HTTP port and the gRPC port admit; none admits no pod      |
| `networkPolicy.scrapers` / `dashboard`   | `[]`                                       | The peers the metrics and admin ports, and a published dashboard, admit  |
| `serviceMonitor.enabled`                 | `false`                                    | A Prometheus Operator ServiceMonitor                                     |
| `serviceMonitor.selfMetrics`             | `true`                                     | Scrape the proxy's own metrics                                           |
| `serviceMonitor.paths`                   | `[]`                                       | Agent paths to scrape, each with its path as a `metrics_path` label      |
| `javaToolOptions`                        | `-XX:MaxRAMPercentage=50.0`                | `JAVA_TOOL_OPTIONS`; the heap is half the [memory limit](#memory)        |
| `extraArgs` / `env` / `envFrom`          | `[]`                                       | Extra command-line arguments and environment variables                   |
| `resources`                              | 100m / 512Mi, limit 768Mi                  | Container resources                                                      |
| `podSecurityContext` / `securityContext` | non-root (1001), read-only root filesystem | `/tmp` is an emptyDir                                                    |
| `automountServiceAccountToken`           | `false`                                    | Mount the ServiceAccount's token in the pod; the proxy never uses it     |

`values.yaml` documents the rest (probes, pod labels and annotations, scheduling, extra volumes).

---
icon: lucide/ship-wheel
---

# Kubernetes

Run Prometheus Proxy on Kubernetes to scrape metrics from services that live inside
firewalled or private clusters.

## Topology

The two components play different roles, and that determines where each one runs:

- The **agent** runs **inside** each target cluster, alongside the services it scrapes. It
  opens an **outbound** gRPC connection to the proxy, so the target cluster never needs an
  inbound firewall rule.
- The **proxy** runs **centrally**, next to Prometheus. Agents connect *in* to it on the gRPC
  port (`50051`), and Prometheus scrapes it on the HTTP port (`8080`).

```mermaid
flowchart TB
  accTitle: The proxy and agent charts in two clusters
  accDescr {
    In the monitoring cluster, Prometheus scrapes the proxy on port 8080, and the proxy listens for agents on gRPC
    port 50051. In the target cluster, behind a firewall, the agent scrapes my-app's /metrics on port 9100 in the
    cluster and connects out to the proxy over gRPC on port 50051.
  }
  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge, as in the demos' diagrams.
  subgraph monitoring["<br>Monitoring cluster"]
    prom["Prometheus"]
    proxy["Prometheus Proxy<br/>:8080 HTTP / :50051 gRPC"]
    prom -- "scrape :8080" --> proxy
  end

  subgraph target["<br>Target cluster (behind firewall)"]
    agent["Prometheus Agent"]
    app["my-app :9100/metrics"]
    agent -- "scrape in-cluster" --> app
  end

  %% The agent connects out to the proxy, so its edge's one arrowhead is at the proxy. The edge is written from the
  %% proxy, which keeps the agent below it, as a two-way edge whose other arrowhead linkStyle takes off. Written from
  %% the agent, it needed an invisible link to keep that order, and the layout bent the edge around the link.
  proxy <-->|"outbound gRPC :50051"| agent
  linkStyle 2 marker-end:none
  %% The firewall class draws the target cluster's edge, the firewall, in the accent, and product the proxy's and the
  %% agent's boxes, as on the home page (javascripts/diagrams.js).
  class target firewall
  class proxy,agent product
```

The agent always initiates the connection, so a target cluster only needs **egress** to the
proxy's gRPC endpoint — no inbound ports are exposed.

!!! tip "See it run"

    The [Kubernetes Demo](kubernetes-demo.md) builds this topology on one laptop: two kind clusters, the charts
    below, and an agent whose targets come from annotated Services, without restarting it.

!!! note "Namespaces in these examples"

    The manifests below put the proxy in a `monitoring` namespace and the agent in `default`.
    Adjust the `namespace` fields and the in-cluster DNS names (e.g.
    `prometheus-proxy.monitoring.svc.cluster.local`) to match your layout.

## Installing with Helm

The repository ships a Helm chart for each side of the firewall, in
[`charts/`](https://github.com/pambrose/prometheus-proxy/tree/master/charts): `prometheus-proxy` for the
monitoring cluster and `prometheus-agent` for each target cluster. Install them from a clone of the repository:

```bash
# In the monitoring cluster, next to Prometheus. agentService adds a LoadBalancer for agents in other clusters.
helm install prometheus-proxy ./charts/prometheus-proxy --namespace monitoring --create-namespace \
  --set agentService.enabled=true

# In each target cluster
helm install prometheus-agent ./charts/prometheus-agent -f agent-values.yaml
```

```yaml
# agent-values.yaml
proxy:
  hostname: proxy.example.com:50051   # the proxy's externally reachable gRPC address
config: |
  agent {
    pathConfigs: [
      { name: "My app", path: my_app_metrics, url: "http://my-app.default.svc.cluster.local:8080/metrics" }
    ]
  }
```

The `url` names the app's Service, which is right for an app with one pod. For one with more, see
[Scraping an App with Several Pods](#scraping-an-app-with-several-pods).

With several target clusters, give each cluster's agent separate paths, such as `east_my_app_metrics` and
`west_my_app_metrics`. Installed from one values file, they'd share a path, and only the last agent to register it
would be scraped: Prometheus would see that cluster's app alone, with `up` at 1.

The charts set up what the manifests below do by hand: the admin-endpoint probes, resource requests, a non-root pod with
a read-only root filesystem and no ServiceAccount token (`automountServiceAccountToken`), and optionally a
ServiceMonitor (`serviceMonitor.enabled`), an agent token from a Secret (`agentToken.existingSecret`), TLS
(`tls.secretName`), each one's dashboard (`dashboard.enabled`, on the pod's loopback only and reached with `kubectl
port-forward`, with a login from `dashboard.login.existingSecret`), a NetworkPolicy that admits each port only from the
pods you list for it (`networkPolicy.enabled`), and, for the agent, a discovery ConfigMap (`discovery.enabled`). A
config that holds secrets, such as `proxy.auth` tokens or credentials in an agent's target URLs, can come from a Secret
(`existingSecret`) instead of the ConfigMap the chart renders. Each chart's README lists its values. The rest of this
page builds the same deployment from plain manifests.

## Deploying the Proxy

Deploy the proxy as a `Deployment` plus a `Service`. Admin and metrics endpoints are enabled
through environment variables so Kubernetes can probe them and Prometheus can scrape them.

```yaml
--8<-- "KubernetesExamples.txt:proxy-deployment"
```

The `Service` above is a `ClusterIP`, which is enough when Prometheus and the agents live in
the same cluster. Prometheus reaches the proxy at
`prometheus-proxy.monitoring.svc.cluster.local:8080`, and same-cluster agents can use the same
DNS name for the gRPC port.

### Exposing gRPC to Remote Agents

When agents run in **other** clusters, they need to reach the proxy's gRPC port from outside.
Expose it with a `LoadBalancer` Service (or an Ingress controller):

```yaml
--8<-- "KubernetesExamples.txt:proxy-expose-grpc"
```

!!! warning "gRPC needs HTTP/2 end to end"

    gRPC runs over HTTP/2. A plain `LoadBalancer` (L4) forwards it transparently. If you put
    an Ingress in front instead, it must support HTTP/2 / gRPC backends (for example, the
    NGINX Ingress `nginx.ingress.kubernetes.io/backend-protocol: GRPC` annotation), and the
    [transport filter](configuration/proxy.md#transport-filter) has to be off on the proxy and its
    agents, as it does where a service mesh's sidecars carry the connection. On NGINX
    Ingress, also set `nginx.ingress.kubernetes.io/proxy-body-size: "0"`: its default, 1 MB,
    cuts off every agent each time its results add up to a megabyte, as
    [nginx Reverse Proxy](advanced.md#nginx-reverse-proxy) explains. Terminate
    or pass through TLS as described under [TLS](#tls). With an agent or a proxy from 4.6.0 or
    earlier, also raise the Ingress's stream timeouts, as
    [nginx Reverse Proxy](advanced.md#nginx-reverse-proxy) explains: on NGINX Ingress, the
    `nginx.ingress.kubernetes.io/proxy-read-timeout` annotation and the controller ConfigMap's
    `client-body-timeout`.

### In a Service Mesh

In an Istio or Linkerd mesh, the proxy's pod gets a sidecar that handles the agent port as HTTP/2, and sends
several agents' calls to the proxy over one connection. The proxy takes each connection for one agent, so paths
go down once a second agent connects. In Istio, with TLS on the agent port, no agent connects at all, since the
sidecar can't read the calls. Have the mesh pass each agent's connection through instead:

- **In Istio,** set `agentAppProtocol: tcp` in the proxy chart's values, or add `appProtocol: tcp` to the `grpc`
  port of each `Service` above.
- **In Linkerd,** mark the port opaque with an annotation on the proxy's pod,
  `config.linkerd.io/opaque-ports: "50051"`, which the chart's `podAnnotations` can set. `appProtocol` helps only
  the agents inside the mesh.
- **Behind a gateway that routes gRPC** to the `Service`, such as Istio's or Traefik's, leave `appProtocol` unset,
  since no agent connects through one with `tcp`. Turn the
  [transport filter](configuration/proxy.md#transport-filter) off instead, on the proxy and on every one of its
  agents. That works in either mesh, but in Istio only without TLS on the agent port. With the filter off, give each
  agent a `proxy.auth` token of its own, since the proxy can't otherwise
  [tell the agents apart](security/index.md#isolation-between-agents).

## Deploying the Agent

The agent's path mappings live in a `ConfigMap`. The proxy hostname is supplied separately
through the `PROXY_HOSTNAME` environment variable, so the same config works regardless of
where the proxy is exposed.

```yaml
--8<-- "KubernetesExamples.txt:agent-config"
```

Each entry in `pathConfigs` maps a proxy `path` (what Prometheus scrapes) to the in-cluster
`url` the agent fetches from. For an app with one pod, point `url` at its Service's DNS name, such as
`http://my-app.default.svc.cluster.local:8080/metrics`.

### Scraping an App with Several Pods

A path's `url` has to reach one instance of the app. A Service sends each new connection to any one of its pods,
and the agent opens one for each scrape, so with two pods or more, a scrape returns the counters of whichever pod
it met. Prometheus stores them all as one series. Each time the count drops, it takes the app for restarted and adds
the other pod's whole count: in a test with two day-old pods, it counted 4.5 million orders where 6,000 were
served. `up` stays 1, and nothing is logged.

To scrape every pod, use one of these:

- **An agent in each pod,** as a [sidecar](#sidecar), with a path named for the pod. Kubernetes gives a container
  its pod's name in `HOSTNAME`, and Prometheus finds the paths through
  [service discovery](service-discovery.md) as pods come and go:

    ```hocon
    agent {
      pathConfigs: [
        { name: "Shop", path: "shop_"${HOSTNAME}"_metrics", url: "http://localhost:9100/metrics" }
      ]
    }
    ```

- **One agent, with a path for each pod of a StatefulSet,** whose pods keep their names. Each has a DNS name through
  the StatefulSet's headless Service, here `shop`:

    ```hocon
    agent {
      pathConfigs: [
        { name: "Shop 0", path: shop_0_metrics, labels: "{\"pod\": \"shop-0\"}"
          url: "http://shop-0.shop.default.svc.cluster.local:9100/metrics" }
        { name: "Shop 1", path: shop_1_metrics, labels: "{\"pod\": \"shop-1\"}"
          url: "http://shop-1.shop.default.svc.cluster.local:9100/metrics" }
      ]
    }
    ```

    Service discovery passes the `labels` on, which keep the pods' series apart. Without service discovery, give each
    path a scrape job.

- **A Prometheus in the cluster** that finds the pods itself, with its `/federate` endpoint as the agent's one target
  ([Prometheus Federation](advanced.md#prometheus-federation)). It suits one agent for a whole cluster best, and an
  app in a Deployment, whose pods' names change.

With a [pair of proxies](production.md#high-availability), which can't use service discovery, give each path a scrape
job. Or run a [consolidated](advanced.md#consolidated-mode) agent in each pod, all with the same path, if the app's
series carry a label that names the pod.

### Updating Targets without Restarting the Agent

With `pathConfigs` alone, changing the target list means updating the `ConfigMap` **and restarting
the agent pod** — which interrupts scraping for every path the agent serves, not just the one that
changed. [Dynamic target discovery](configuration/agent.md#dynamic-target-discovery) removes the
restart: mount a *second* `ConfigMap` holding a `paths` list and point `agent.discovery` at it. The
agent re-reads the file on an interval and reconciles — targets added to the `ConfigMap` start
scraping within the interval, removed ones unregister, and untouched paths never stop.

```yaml
apiVersion: v1
kind: ConfigMap
metadata:
  name: agent-targets
data:
  targets.conf: |
    paths = [
      { name = "app1", path = "app1_metrics", url = "http://app1.default.svc.cluster.local:9090/metrics" }
      { name = "app2", path = "app2_metrics", url = "http://app2.default.svc.cluster.local:9090/metrics" }
    ]
```

Each `url` here has to reach [one instance](#scraping-an-app-with-several-pods) too.

Mount it into the agent pod as a directory, beside the main config:

```yaml
--8<-- "KubernetesExamples.txt:agent-targets-mount"
```

Kubernetes never updates a `subPath` mount in a running pod. That suits the main config, which the agent reads only
once, but a target list mounted that way stays as it was when the pod started, and nothing is logged.

Then enable discovery in the agent's main config:

```hocon
agent {
  discovery {
    enabled = true
    file.path = "/etc/prometheus-proxy/targets.conf"
    reconcileIntervalSecs = 30
  }
}
```

Discovery **polls** the file rather than using inotify precisely because of how Kubernetes delivers
`ConfigMap` updates (atomic symlink swaps that file watchers often miss). Note that a kubelet can
take up to a minute to propagate a `ConfigMap` change to the mounted volume — that delay is
Kubernetes's, and comes on top of the reconcile interval. A file that's malformed, or has no `paths` key, is
skipped, keeping the last-known-good target set, so a bad edit never tears down working targets, even when the
agent reconnects to the proxy while the file is still bad. To remove every target, write `paths = []`.
Keep discovery targets in a **separate** `ConfigMap` from the agent's main config: whatever
automation writes the target list then can't touch ports, TLS, or the proxy address.

### Standalone Deployment

The common pattern is a single agent Deployment per cluster that scrapes several in-cluster
endpoints, each of them [one instance](#scraping-an-app-with-several-pods) of an app:

```yaml
--8<-- "KubernetesExamples.txt:agent-deployment"
```

Set `PROXY_HOSTNAME` to the proxy's externally reachable address (the `LoadBalancer` host from
[above](#exposing-grpc-to-remote-agents)), including the gRPC port if it is not the default
`50051`.

Keep it at one replica, as above, or the agent chart's `replicaCount: 1`. Every replica runs the same config and
registers the same paths: without consolidated mode the last to register serves them and the others sit idle, and
with it the proxy joins their answers, so Prometheus gets every series once per replica and drops the duplicates,
logging an error for each target on every scrape; see [Consolidated Mode](advanced.md#consolidated-mode).

Kubernetes replaces a failed agent pod on its own, in about a second in the [Kubernetes Demo](kubernetes-demo.md).
When the pod's node is lost, it takes almost six minutes, and the agent's paths are gone until then. The pod's
`tolerations` can cut that to about 80 seconds, as the agent chart's README
[shows](https://github.com/pambrose/prometheus-proxy/blob/master/charts/prometheus-agent/README.md#when-the-agents-node-is-lost).

### Sidecar

Alternatively, run the agent as a sidecar next to a single application pod and scrape it over
`localhost`:

```yaml
--8<-- "KubernetesExamples.txt:agent-sidecar"
```

With the sidecar pattern the agent's `url` should point at `http://localhost:9100/metrics`
rather than a Service DNS name.

`enableServiceLinks: false` applies to the app's container too, so Kubernetes no longer gives it variables for other
Services, such as `REDIS_SERVICE_HOST`. If your app reads one, leave the line out. The agent then ignores a Service's
address in its port variables, and logs that it did; 4.11.0 and earlier refuse to start on one.

In a rolling update, the new pod's agent takes the path as soon as it connects, even before the pod is ready or its app
answers. From then on, Prometheus scrapes only the new pod. If the app's container has a readiness probe, the old pod
serves every request until the new one passes it, and goes unscraped meanwhile. If the new one never passes, that lasts
until you fix it or roll it back. To keep both pods scraped, give each one's agent a separate path, or run consolidated
agents, as for [an app with several pods](#scraping-an-app-with-several-pods).

!!! tip "Native sidecar containers"

    On Kubernetes 1.29+ you can run the agent as a native sidecar — an entry in
    `initContainers` with `restartPolicy: Always` — so it starts before the app container and
    is tracked by the pod's lifecycle. The plain multi-container form above works on all
    versions.

## Prometheus Integration

Prometheus scrapes the **proxy**, using the agent `path` as the `metrics_path`. The path must
match the `path` value from the agent `ConfigMap`.

=== "Scrape config"

    Add a job to `prometheus.yml` pointing at the proxy Service:

    ```yaml
    --8<-- "KubernetesExamples.txt:prometheus-scrape"
    ```

=== "ServiceMonitor (Operator)"

    If you run the Prometheus Operator (e.g. `kube-prometheus-stack`), use a `ServiceMonitor`
    instead:

    ```yaml
    --8<-- "KubernetesExamples.txt:servicemonitor"
    ```

    The `release` label must match your Prometheus instance's `serviceMonitorSelector`. Add
    one entry under `endpoints` for each registered proxy path, each with the `relabelings`: Prometheus
    scrapes every path at the same address and doesn't keep the path, so without that label the series of
    two paths, `up` included, would be one. The proxy chart's `serviceMonitor.paths` writes the same entries.

!!! tip "Dynamic path discovery"

    Rather than listing every path by hand, enable the proxy's service-discovery endpoint and
    let Prometheus pull the target list with `http_sd_config`. See
    [Prometheus Service Discovery](service-discovery.md). (This is the *Prometheus-facing* half; the
    *agent-facing* half — picking up target changes inside the cluster without a restart — is
    [dynamic target discovery above](#updating-targets-without-restarting-the-agent). The two
    compose: discovered paths appear in the service-discovery output like any other.
    **Caveat:** if you run an [HA proxy pair](production.md#high-availability), scrape with
    `static_config` instead — a standby proxy returns an empty discovery list, which
    `http_sd_config` treats as "delete these targets".)

## TLS

To secure the proxy ↔ agent gRPC channel, bundle the proxy's certificate files into a `Secret` and
mount it into the proxy container:

```bash
--8<-- "KubernetesExamples.txt:tls-secret"
```

```yaml
--8<-- "KubernetesExamples.txt:tls-mount"
```

The environment variables point the proxy at the files under `/app/certs`.
`TRUST_CERT_COLLECTION_FILE_PATH` turns on mutual TLS; leave it out for TLS without client certificates.
The agent needs a separate `Secret`, in its namespace: the CA that signed the proxy's certificate,
plus a client certificate and key for mutual TLS, given in the same three variables. Each chart's `tls`
values (`tls.secretName` and the file names in it) set this up from such a `Secret`. See
[TLS Setup](security/tls.md) for the full configuration, including mutual authentication. The
[Kubernetes Demo](kubernetes-demo.md#mutual-tls-refuses-an-agent-without-a-certificate) runs both charts with mutual
TLS, from Secrets it makes with `openssl`, and shows the proxy refusing an agent without a client certificate.

The proxy and the agent read their certificates only at startup, so restart each one after its `Secret` changes, as
when cert-manager renews a certificate ([Renewing a Certificate](security/tls.md#renewing-a-certificate)):

```bash
kubectl rollout restart deploy/prometheus-proxy --namespace monitoring
kubectl rollout restart deploy/prometheus-agent --namespace default
```

## Health Probes & Resources

The proxy and agent Deployments above wire Kubernetes probes to the admin endpoints:

| Probe            | Proxy       | Agent              |
|:-----------------|:------------|:-------------------|
| `livenessProbe`  | `GET /ping` | `GET /ping`        |
| `readinessProbe` | `GET /ping` | `GET /healthcheck` |

`/ping` returns `pong` while the process is up. `/healthcheck` returns each health check's status, and a
non-200 when any is unhealthy.

The proxy's readiness probe is `/ping` because its `/healthcheck` measures load. Each agent stays connected to
one proxy pod, so taking a busy pod out of the Service doesn't move its load elsewhere: the scrapes for its
agents' targets fail until it's ready again. Alert on the proxy's `/healthcheck` instead. It turns unhealthy
when the scrapes or chunked transfers in flight reach 80% of `maxInFlightScrapeRequests`, or one agent's
queue reaches `scrapeRequestBacklogUnhealthySize`. That queue holds the requests an agent hasn't taken yet, so it
fills when an agent that gets many scrapes stops answering, or is still registering its paths, never because it's busy.
A busy JVM agent's requests wait in the agent, whose own `/healthcheck` turns unhealthy.

Both endpoints are served on the **admin** port (`8092` for the proxy, `8093` for the agent),
which requires `ADMIN_ENABLED=true`. The manifests also set conservative CPU/memory
`requests` and `limits` — tune them to your scrape volume and payload sizes.

## Next Steps

<div class="pp-ways" markdown>

- [Agent Configuration](configuration/agent.md)

    Path configs, HTTP client tuning, and scrape options

- [Security & TLS](security/index.md)

    Secure the proxy-agent channel with TLS and mutual authentication

- [Prometheus Service Discovery](service-discovery.md)

    Let Prometheus discover proxied targets dynamically

- [Monitoring](monitoring.md)

    Scrape the proxy's and agent's operational metrics

</div>

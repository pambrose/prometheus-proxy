---
icon: lucide/boxes
description: >-
  A demo that runs the proxy and an agent with the Helm charts on two kind clusters, the agent's cluster exposing
  nothing.
---

# Kubernetes Demo

The [Basics Demo](basics-demo.md), the [Network Demo](network-demo.md), and the [nginx Demo](nginx-demo.md) show the
proxy, its dashboard, and the link through the firewall. This fourth demo deploys the same proxy and agent the way a
platform team would run them: on two [kind](https://kind.sigs.k8s.io/) clusters, with the project's Helm charts, and
Kubernetes doing the operating. It shows that the target cluster exposes nothing, how the agent's dashboard inside it
reaches you all the same, relayed through the proxy and direct through `kubectl port-forward`, that annotating a Service
is all it takes for Prometheus to scrape it, that Kubernetes replaces a lost agent by itself, what a change to the
agent's config costs next to a change to its targets, and how mutual TLS refuses an agent without a certificate. Every
screenshot on this page comes from it. Unlike the other demos, it needs kind, `kubectl`, and Helm as well as Docker: see
[Running It](#running-it).

``` mermaid
%%{init: {'flowchart': {'curve': 'linear'}}}%%
graph TB
  accTitle: The Kubernetes Demo's two clusters
  accDescr {
    In pp-monitoring, outside the firewall, Prometheus on port 9290 discovers and scrapes paths through the
    prometheus-proxy chart, dashboard 8294. In pp-target, behind the firewall with nothing exposed, the
    prometheus-agent chart, dashboard 8295 through kubectl port-forward, connects out over gRPC, with mutual TLS, to a
    NodePort of the proxy and fetches metrics over HTTP from the orders, payments, shipping, and search services.
    targets-sync watches those services and writes the agent-targets ConfigMap, which is mounted in the agent.
  }
  P[Prometheus :9290] -->|discovery and scrapes| Proxy[prometheus-proxy chart, dashboard :8294]
  %% The agent connects out to the proxy, so its edge's one arrowhead is at the proxy. The edge is written from the
  %% proxy, which keeps the agent below it, as a two-way edge whose other arrowhead linkStyle takes off. Written from
  %% the agent, it needed an invisible link to keep that order, and the layout bent the edge around the link.
  Proxy <-->|outbound gRPC, mutual TLS, to a NodePort| Agent[prometheus-agent chart, dashboard :8295 by kubectl port-forward]
  Agent -->|HTTP fetch| Svc[orders, payments, shipping, search]
  Sync[targets-sync] -->|watches| Svc
  Sync -->|writes| CM[agent-targets ConfigMap]
  CM -->|mounted| Agent
  linkStyle 1 marker-end:none

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge. Mermaid's subGraphTitleMargin moved the titles down without growing the zones, and moved the
  %% edges' labels onto their arrowheads.
  subgraph pp-monitoring ["<br>pp-monitoring: outside the firewall"]
    P
    Proxy
  end

  %% The firewall class draws this zone's edge, the firewall, in the accent, and product the charts' boxes, the proxy's
  %% and the agent's, as on the home page (javascripts/diagrams.js).
  subgraph pp-target ["<br>pp-target: behind the firewall, nothing exposed"]
    Agent
    Sync
    CM
    Svc
  end
  class pp-target firewall
  class Proxy,Agent product
```

## Running It

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/), `git`, GNU `make`, and
`curl`, as the other demos do, and also [kind](https://kind.sigs.k8s.io/docs/user/quick-start/#installation) 0.33.0 or
later, [`kubectl`](https://kubernetes.io/docs/tasks/tools/) 1.36 to 1.38, and
[Helm](https://helm.sh/docs/intro/install/) 3 or 4. The clusters run Kubernetes 1.37, the version of the node image the
demo pins, and kubectl supports one minor version either side of it; `demo.sh` checks for each, and for kind's and
Helm's versions. kind runs each cluster's node as a container, which uses about 1 to 1.5 GiB of memory, so give Docker
Desktop about 4 GB (its Resources settings). If kind can't create a cluster, see its [known
issues](https://kind.sigs.k8s.io/docs/user/known-issues/).

`make up` installs the latest release's proxy and agent images, which each cluster pulls from Docker Hub, so it needs no
JDK. Until a release with everything the demo shows is on Docker Hub, it builds them from the checkout instead, which
needs a JDK 17 or later, as `make up-local` always does.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists
its targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/kubernetes
make up      # creates both clusters, installs everything, prints the screens page's URL
make tour    # walks through the guided tour, pausing before each step
make down    # deletes both clusters
```

The first `make up` pulls the kind node image, and each new cluster pulls its images, the proxy's and Prometheus's or
the agent's and Python's, which takes a few minutes. After that, `make up` on running clusters takes under a minute.

Then open the proxy's [screens page](screens-page.md#screens), <http://localhost:8294/>, one browser tab that holds
every screen in the demo, each in a separate tab: the proxy's dashboard, Prometheus, and a [relayed agent
dashboard](screens-page.md#agent-screens), marked with a signal, which the proxy shows through the agent's connection,
in a tab named for the agent's pod. `make open` opens it, and the tour's links open in it.

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8294/> | `KUBERNETES_DEMO_DASHBOARD_PORT` |
| Proxy dashboard | <http://localhost:8294/dashboard> | `KUBERNETES_DEMO_DASHBOARD_PORT` |
| Direct agent dashboard | <http://localhost:8295/dashboard>, while `./demo.sh agent-dashboard` runs | `KUBERNETES_DEMO_AGENT_DASHBOARD_PORT` |
| Prometheus | <http://localhost:9290> (targets at `/targets`) | `KUBERNETES_DEMO_PROMETHEUS_PORT` |
| The proxy's service discovery | <http://localhost:8280/discovery> | `KUBERNETES_DEMO_PROXY_PORT` |
| `kubectl` | `kubectl --context kind-pp-monitoring …` and `kubectl --context kind-pp-target …` | — |

Each port is the [Basics Demo](basics-demo.md)'s plus 200, so the demos can run side by side. kind publishes the ports,
through NodePort Services in the monitoring cluster, when it creates `pp-monitoring`, so if one is already taken, set
its variable from the table, all but the direct agent dashboard's, for the `make up` that creates the clusters, for
example `KUBERNETES_DEMO_PROMETHEUS_PORT=9291 make up`. You set it once: every command after reads the ports back from
the running cluster, which keeps them until `make down` deletes it, and `make up` says so, before it builds anything, if
a variable asks for another. The proxy dashboard's link into Prometheus keeps the default port (`config/proxy.conf`).

Every port binds to `127.0.0.1` only. The dashboard runs without its login, so this setup is for a laptop, not for
anything shared.

The direct agent dashboard is the exception, since the target cluster publishes no port: `./demo.sh agent-dashboard`
reaches it with `kubectl port-forward`, on `localhost` only, and holds its port only while it runs.
`KUBERNETES_DEMO_AGENT_DASHBOARD_PORT` moves it without recreating a cluster. Nothing keeps it, so give it to each
`./demo.sh agent-dashboard` and `make tour`, or export it in your shell. The relayed agent dashboard needs no port: it
comes through the proxy.

## What's Running

| Cluster | Workload | Role |
|---|---|---|
| `pp-monitoring` | `prometheus-proxy` | The proxy, from the `prometheus-proxy` chart, with its dashboard and [service discovery](service-discovery.md) on, and its gRPC port a NodePort (the chart's `agentService`) for the agent in the other cluster, with mutual TLS. |
| `pp-monitoring` | `prometheus` | Prometheus. Its one job finds every target through the proxy's `/discovery`, and scrapes each through the proxy, every 5 seconds. |
| `pp-target` | `prometheus-agent` | The agent, from the `prometheus-agent` chart, named for its pod. It dials the proxy's NodePort over mutual TLS, with a client certificate and a token from Secrets, and takes its targets from a ConfigMap it re-reads every 5 seconds ([dynamic target discovery](configuration/agent.md#dynamic-target-discovery)). Its [dashboard](agent-dashboard.md) is on, in its pod only, not on its Service. |
| `pp-target` | `targets-sync` | Lists and watches the Services in the `apps` namespace, and writes each one annotated `prometheus-proxy/path` into the agent's targets ConfigMap. Part of the demo, not the product. |
| `pp-target` | `orders`, `payments`, `shipping` | Simulated services, each behind a ClusterIP Service annotated `prometheus-proxy/path`. |

The charts get nothing but a values file each, a config file, the proxy's address, and the Secrets `make up` creates.

## The Helm Installs

`make up` installs each chart with `helm upgrade --install`, and prints the command as it runs it. From
`demos/kubernetes`, with the release the docs give:

```bash
helm --kube-context kind-pp-monitoring --namespace monitoring upgrade --install prometheus-proxy \
    ../../charts/prometheus-proxy -f values/proxy.yaml --set-file config=config/proxy.conf \
    --set-string image.tag="${RELEASE:?the release}" --wait --timeout 5m
helm --kube-context kind-pp-target --namespace monitoring upgrade --install prometheus-agent \
    ../../charts/prometheus-agent -f values/agent.yaml --set-file config=config/agent.conf \
    --set proxy.hostname="${NODE_IP:?the pp-monitoring node address}:${NODE_PORT:?the proxy gRPC NodePort}" \
    --set-string image.tag="${RELEASE:?the release}" --wait --timeout 5m
```

The proxy chart's install also gives the proxy two `env` entries, the addresses its screens page opens the agent's
dashboard and Prometheus at, and `make up-local` sets the image built from this checkout in place of a release's tag.

Before either install, `make up` creates the Secrets the values files name: `agent-token` in both clusters, and the
certificates for the agent's mutual TLS with the proxy, which it makes with `openssl` in `build/tls`: a CA, the proxy's
certificate, issued to the `pp-monitoring` node's address that the agent dials, and the agent's client certificate.
`proxy-tls` holds the proxy's certificate and key and the CA; `agent-tls` holds the agent's and the CA. `make down`
deletes `build/tls` with the clusters.

The proxy's values file turns on its dashboard, makes its gRPC port a NodePort, the chart's `agentService`, for the
agent in the other cluster, since kind has no load balancer, and has the proxy require mutual TLS on it, from
`proxy-tls`:

```yaml
--8<-- "demos/kubernetes/values/proxy.yaml"
```

The agent's values file gives it its token from the same Secret, its client certificate from `agent-tls`, its targets
from the `agent-targets` ConfigMap, which it re-reads every 5 seconds, its dashboard, and its pod's name:

```yaml
--8<-- "demos/kubernetes/values/agent.yaml"
```

On a cloud cluster, the proxy's `agentService` is a LoadBalancer, the chart's default, the agent's `proxy.hostname` is
its address, the certificates in the two `tls.secretName` Secrets come from your CA or from cert-manager, and the
proxy's dashboard requires a login, its password in a Secret (`dashboard.login.existingSecret`).
[Kubernetes](kubernetes.md) covers each.

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to where this page covers it.

| Part | What it shows | Why it matters |
|---|---|---|
| 1. [Two clusters, no inbound access](#the-helm-charts-on-two-clusters-with-no-inbound-access) | The proxy chart in one cluster, and the agent chart in another that exposes nothing | Nothing in the monitored cluster opens to the outside |
| 2. [Relayed and direct agent dashboards](#the-agents-own-dashboard-reached-with-kubectl-port-forward) | The agent's dashboard relayed through the proxy and direct through `kubectl port-forward`, and Scrape now against cluster-local URLs | The agent's view, reached without exposing anything new |
| 3. [Annotate a Service, and Prometheus scrapes it](#annotate-a-service-and-prometheus-scrapes-it) | An annotated Service is scraped within seconds, and leaves when the annotation does, with no restart | A team adds monitoring with one annotation |
| 4. [Kubernetes replaces a deleted agent pod](#kubernetes-replaces-a-deleted-agent-pod-in-about-a-second) | A deleted agent pod is replaced, and the new one registers every path again | The Deployment heals a lost agent by itself, at the cost of a scrape |
| 5. [A config change and a targets change](#a-config-change-restarts-the-agent-a-targets-change-doesnt) | A change to the agent's main config replaces its pod, where part 3's change of targets didn't | Why the chart keeps targets in a separate ConfigMap |
| 6. [Mutual TLS refuses an agent without a certificate](#mutual-tls-refuses-an-agent-without-a-certificate) | An agent with the token but no client certificate is refused during the TLS handshake | The token crosses only inside TLS, and isn't enough on its own |

## Scenarios

The commands that add, remove, or replace something print how long it took; the times on this page were measured on an
Apple-silicon laptop.

### Two Clusters, No Inbound Access { #the-helm-charts-on-two-clusters-with-no-inbound-access }

```bash
./demo.sh clusters    # pp-target's Services, each cluster's Helm release, and Prometheus's one job
```

``` { .text .pp-output title="./demo.sh clusters" }
$ kubectl --context kind-pp-target get services --all-namespaces
NAMESPACE     NAME               TYPE        CLUSTER-IP      EXTERNAL-IP   PORT(S)                  AGE
apps          orders             ClusterIP   10.96.135.38    <none>        8000/TCP                 2m27s
apps          payments           ClusterIP   10.96.151.15    <none>        8000/TCP                 2m27s
apps          shipping           ClusterIP   10.96.20.183    <none>        8000/TCP                 2m27s
default       kubernetes         ClusterIP   10.96.0.1       <none>        443/TCP                  3m8s
kube-system   kube-dns           ClusterIP   10.96.0.10      <none>        53/UDP,53/TCP,9153/TCP   3m7s
monitoring    prometheus-agent   ClusterIP   10.96.100.246   <none>        8083/TCP                 2m27s
```

Every Service in the target cluster is ClusterIP: nothing in it can be reached from outside, and kind maps none of its
ports to the host but the API server's, for `kubectl`. The agent opened its connection to the proxy; nothing connected
in. `helm list` shows the proxy chart in one cluster and the agent chart in the other, and Prometheus's config names no
target in the target cluster: its one job asks the proxy's `/discovery` what to scrape.

<figure markdown="span">
  ![The agent, named for its pod, with its four paths](images/kubernetes-demo/agent.webp#only-dark){ loading=lazy }
  ![The agent, named for its pod, with its four paths](images/kubernetes-demo/agent-light.webp#only-light){ loading=lazy }
  <figcaption>The agent on the dashboard, under its pod's name, connected from the target cluster</figcaption>
</figure>

The dashboard lists one agent, under its pod's name, the one `kubectl` shows: the agent chart sets `AGENT_NAME` from the
pod with the downward API. It has four paths: its own metrics, from its config, and the three services, from
discovery.

<figure markdown="span">
  ![Prometheus's targets, every one found through the proxy](images/kubernetes-demo/targets.webp#only-dark){ loading=lazy }
  ![Prometheus's targets, every one found through the proxy](images/kubernetes-demo/targets-light.webp#only-light){ loading=lazy }
  <figcaption>Prometheus's targets: every one found through the proxy's /discovery, and scraped through the proxy</figcaption>
</figure>

### Relayed and Direct Agent Dashboards { #the-agents-own-dashboard-reached-with-kubectl-port-forward }

The proxy's dashboard shows what the proxy sees. The agent's [dashboard](agent-dashboard.md) shows its side of the
firewall. The target cluster exposes nothing, so the proxy shows it as a relayed agent dashboard, through the connection
the agent opened from the target cluster, in the screens page's tab named for the agent's pod, which a link names the
same way: `http://localhost:8294/screens#<pod name>`, as `./demo.sh tour` prints it.

The Paths view lists the agent's four paths, each registered with the proxy: its own metrics, static, from its config,
and the three services, discovered, with the cluster-local URLs the agent scrapes. A path's Scrape now has the agent
fetch its target at once, from inside the target cluster, the only place its address resolves. The Connection view
shows, under Discovery, the file the chart mounts from the targets ConfigMap, read every 5 seconds.

The agent also serves a direct agent dashboard, on its port, which the chart's notes tell an operator to reach with
`kubectl port-forward`:

```bash
./demo.sh agent-dashboard   # in a second terminal: kubectl port-forward to the direct agent dashboard, until Ctrl-C
```

The demo turns it on with the agent chart's `dashboard.enabled`, and the chart leaves its port off the agent's Service,
so the target cluster still exposes nothing. `agent-dashboard` carries `localhost:8295` through the target cluster's API
server to the agent's pod: only someone `kubectl` lets into the cluster can reach it, at
<http://localhost:8295/dashboard>. The relayed agent dashboard needs neither: the agent shows its dashboard on a proxy
with agent screens on unless `agent.dashboard.showOnProxy` is false. The direct one answers even while the agent can't
reach the proxy, where the relayed one can't;
[Direct and Relayed Agent Dashboards](agent-dashboard.md#direct-and-relayed-agent-dashboards) compares the two.

Every agent's dashboard has the same views, relayed or direct. The [Ktor Demo](ktor-demo.md#the-agents-own-dashboard)
walks through them, and the [Basics Demo](basics-demo.md#an-agents-own-dashboard-shows-a-refused-path-and-a-lost-proxy)
shows how they read when the proxy goes away.

The agent keeps its Activity view's list in memory, so each pod starts a new list, in a new relayed agent dashboard on
the screens page. A port-forward reaches one pod, so once the agent's pod is replaced, as in the scenarios below that
delete the pod or change its config, it fails at the next request: run `./demo.sh agent-dashboard` again to reach the
new one.

### Annotate a Service, and Prometheus Scrapes It

```bash
./demo.sh add-service     # deploys search, then its Service, annotated prometheus-proxy/path: search_metrics
```

targets-sync sees the new Service and writes it into the agent's targets ConfigMap. The kubelet copies the ConfigMap
into the agent's pod, the agent re-reads it and registers the path, and Prometheus picks it up from the proxy's
`/discovery`. The path was in `/discovery` up to about 10 seconds after the Service was created, and in Prometheus up
to about 10 seconds after that, at a 5-second discovery refresh. Nothing restarted: the agent's pod is the same one,
and no other path missed a scrape. targets-sync gives the agent the Service's URL, which is right here, where each
service has one pod; [Scraping an App with Several Pods](kubernetes.md#scraping-an-app-with-several-pods) covers one with
more. The screens page shows the proxy dashboard's Paths view beside Prometheus's
targets, where the path reaches one, then the other: <http://localhost:8294/screens#proxy/paths+prometheus/targets>

<figure markdown="span">
  ![The proxy's Paths view beside Prometheus's targets, with search_metrics on both](images/kubernetes-demo/screens.webp#only-dark){ loading=lazy }
  ![The proxy's Paths view beside Prometheus's targets, with search_metrics on both](images/kubernetes-demo/screens-light.webp#only-light){ loading=lazy }
  <figcaption>The proxy's screens page: search_metrics on the proxy's Paths view, from discovery, and up in Prometheus's targets</figcaption>
</figure>

<figure markdown="span">
  ![The Paths view, with search_metrics from discovery](images/kubernetes-demo/discovered.webp#only-dark){ loading=lazy }
  ![The Paths view, with search_metrics from discovery](images/kubernetes-demo/discovered-light.webp#only-light){ loading=lazy }
  <figcaption>search_metrics on the Paths view, its source disc: from discovery, not the agent's config</figcaption>
</figure>

On a production kubelet, the delay is mostly the kubelet's. It copies a changed ConfigMap into the pods that mount it on
its periodic sync, every `syncFrequency`, which is a minute by default; the demo's target cluster lowers it to 5
seconds. With the default, which the demo's monitoring cluster keeps, the same change took 63 to 74 seconds to reach a
pod; with 5 seconds, 1 to 7. The agent's re-read, `agent.discovery.reconcileIntervalSecs`, comes on top, so in the
demo the two take about as long as each other. `./demo.sh remove-service` removes the annotation, and the path leaves
`/discovery` within about 10 seconds, again without a restart. On the agent's dashboard, `search_metrics` joined the
Paths view as discovered and registered, and left it again, each with a line in its Activity view. Prometheus's last
scrape of search fails: the agent lets the path go before Prometheus's next discovery refresh drops the target, so the
scrape that lands in between gets a 404 from the proxy, which logs `WARN Invalid path request /search_metrics`, and
`up{job="search"}` ends at 0.

The [Basics Demo](basics-demo.md) shows dynamic discovery itself, from a file; here Kubernetes drives it. targets-sync
is the demo's: a discovery source in the agent that read Services itself would replace it.

### Kubernetes Replaces a Deleted Agent Pod { #kubernetes-replaces-a-deleted-agent-pod-in-about-a-second }

```bash
./demo.sh delete-agent-pod   # deletes the agent's pod; its Deployment starts another
```

``` { .text .pp-output title="./demo.sh delete-agent-pod" }
$ kubectl --context kind-pp-target -n monitoring delete pod prometheus-agent-8588c987c9-dqns8 --wait=false
pod "prometheus-agent-8588c987c9-dqns8" deleted from monitoring namespace
prometheus-agent-8588c987c9-llglr is on the dashboard with its paths, 2s after
  Scrapes of orders_metrics through the proxy failed for about 1s.
```

The Deployment starts a new pod at once. Its agent connects out to the proxy and registers every path again, under its
pod's name, about 1.3 seconds after the delete, and scrapes through the proxy fail for about a second meanwhile: a
Prometheus scrape that lands in it fails, and the next succeeds. Nobody touched the agent. In Prometheus, each target's
`agent` label is the pod's name, so the new pod's scrapes start new series, as a `pod` label's would.

<figure markdown="span">
  ![The Activity view, as the agent's pod is replaced](images/kubernetes-demo/replaced.webp#only-dark){ loading=lazy }
  ![The Activity view, as the agent's pod is replaced](images/kubernetes-demo/replaced-light.webp#only-light){ loading=lazy }
  <figcaption>The Activity view, newest first: the new pod's agent arriving with every path, the old one leaving, and below, the search service's path coming and going</figcaption>
</figure>

On the screens page, the old pod's agent's tab turns red, keeping its last state, and the new pod's agent gets a new
tab, named for its pod. Its Activity view lists only its start, where the proxy's saw both pods: shift-click the new
pod's tab to put it beside the proxy's Activity view, <http://localhost:8294/screens#proxy/activity>. A port-forward
from `./demo.sh agent-dashboard` reached the old pod, so it fails at the next request: run it again to reach the new
one.

### A Config Change and a Targets Change { #a-config-change-restarts-the-agent-a-targets-change-doesnt }

```bash
./demo.sh change-config      # helm upgrade with a change to the agent's main config
```

``` { .text .pp-output title="./demo.sh change-config" }
Upgrading the prometheus-agent chart with config/agent-change.conf added to its main config
$ helm --kube-context kind-pp-target --namespace monitoring upgrade prometheus-agent ../../charts/prometheus-agent \
    --reuse-values --set-file config=<(cat config/agent.conf config/agent-change.conf)
prometheus-agent-85db4c79cb-s6d98 is on the dashboard with its paths, 2s after
  Scrapes of orders_metrics through the proxy failed for about 2s.
```

The change turns on the agent's JVM metrics. The chart renders the agent's config into a ConfigMap and stamps the pod
with its checksum, so the upgrade replaces the pod, and the chart's `strategy: Recreate` stops the old one before
starting the new, since both would register the same paths. That's a gap: scrapes through the proxy fail for about
1.3 seconds, which the script gives to the nearest second. Compare the annotated Service above, where the targets
changed and nothing restarted. That's why the agent chart keeps the targets in a separate ConfigMap, which the
agent re-reads in place, apart from its main config, which only a restart applies. `./demo.sh restore-config` puts the
original config back, with another replacement.

### Mutual TLS Refuses an Agent without a Certificate

```bash
./demo.sh agent-without-cert        # a second agent, with the token, but no client certificate
./demo.sh agent-without-cert-stop
```

The agent and the proxy authenticate each other with mutual TLS: each presents a certificate signed by the demo's CA, so
the token crosses only inside TLS, and isn't enough on its own. `agent-without-cert` starts a Pod beside the agent's,
with its image, its config, and its token, and only `ca.pem` from `agent-tls`: it trusts the proxy, but has no client
certificate. The proxy's `tls.caFile` has it ask every agent for one, so it ends the handshake with a
`certificate_required` alert before it reads any gRPC call, the token's included:

``` { .text .pp-output title="./demo.sh agent-without-cert" }
Starting agent-without-cert in pp-target: the agent's image, config, and token, and the CA from agent-tls, but no client certificate
$ kubectl --context kind-pp-target apply -f -   # the Pod, from agent_without_cert_pod
What agent-without-cert logged of its first try to connect, which ends with why it failed:
18:15:56.681 WARN  [AgentGrpcService.kt:641] - Cannot connect to proxy at 172.20.0.2:32628 using TLS (no mutual auth) - OpenSslException: error:1000045c:SSL routines:OPENSSL_internal:TLSV1_ALERT_CERTIFICATE_REQUIRED
```

The agent tries again every 3 seconds. The proxy dashboard still lists one agent, the chart's, and its Activity view
shows nothing of `agent-without-cert`: the proxy refused a TLS connection, and never saw an agent. The chart's agent,
which mounts all of `agent-tls`, logs `Connected to proxy at ... using TLS with mutual auth`.

`openssl x509 -in build/tls/proxy.pem -noout -text` shows the proxy's certificate: issued by the demo's CA, to the
`pp-monitoring` node's address the agent dials, under Subject Alternative Name, which is how the agent checks it's
talking to the proxy. The agent's certificate is issued for client authentication. On a cluster of your own, they'd
come from your CA, or from cert-manager; [TLS Setup](security/tls.md#creating-certificates) covers making them, and the
restart a [renewed one](security/tls.md#renewing-a-certificate) needs.

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh clusters` | Shows the target cluster's Services, each cluster's Helm release, and Prometheus's scrape config | `kubectl get services`, `helm list`, and Prometheus's ConfigMap |
| `demo.sh add-service` / `remove-service` | Deploys the search service and then its annotated Service; or removes the annotation and then deletes both | `kubectl apply` / `kubectl annotate ... prometheus-proxy/path-`; targets-sync rewrites the `agent-targets` ConfigMap, which the kubelet copies into the agent's pod |
| `demo.sh delete-agent-pod` | Deletes the agent's pod, and reports when its replacement registered and how long scrapes failed | `kubectl delete pod`; the agent's Deployment starts a replacement |
| `demo.sh change-config` / `restore-config` | Upgrades the agent chart with or without the config change, and reports the replacement the same way | `helm upgrade --set-file config=...`; the config's checksum on the pod template makes the Deployment replace the pod |
| `demo.sh agent-without-cert` / `agent-without-cert-stop` | Starts a second agent with the token and the CA but no client certificate, and shows the proxy refusing it; or removes it | `kubectl apply` of a Pod that mounts only `ca.pem` from `agent-tls`; the proxy's `tls.caFile` requires a client certificate |
| `demo.sh agent-dashboard` | Forwards `localhost:8295` to the direct agent dashboard, in the foreground, until Ctrl-C or the first request after the agent's pod is replaced | `kubectl port-forward deploy/prometheus-agent 8295:8095`, through the target cluster's API server |
| `make tour [PART=n]` | Walks through the guided tour, from part 1 or the one given, pausing before each step |  |
| `make status` | Both clusters' pods and Services, the Helm releases, and the URLs |  |
| `make logs [SERVICE=name]` | Follows a workload's logs: `agent`, the default, `proxy`, `prometheus`, `targets-sync`, or a service |  |
| `make open` | Opens the proxy's screens page, which holds its dashboard, the agent's, and Prometheus's targets, in the browser |  |

`remove-service`, `restore-config`, and `agent-without-cert-stop` undo every scenario. For a clean slate,
`make down && make up`.

## Next Steps { #going-further }

- The demo's [README](https://github.com/pambrose/prometheus-proxy/tree/master/demos/kubernetes) has these scenarios
  as a guided tour, explaining how each one works, and lists the files that set the demo up,
  including how `make up` connects the two clusters. It also says why the demo runs one agent, not two consolidated
  replicas.
- [Kubernetes](kubernetes.md) is the guide to the deployment itself: the charts, exposing the proxy's gRPC port to
  other clusters, and updating targets without restarting the agent.
- [Agent Configuration](configuration/agent.md#dynamic-target-discovery) covers dynamic target discovery, which the
  agent's targets ConfigMap feeds.
- [Agent Dashboard](agent-dashboard.md) covers the agent's dashboard: each view, Scrape now, and its login, which the
  agent chart's `dashboard.login.existingSecret` turns on.
- The other demos, in the order the [Demos](demos/index.md) page gives them:
    - [Basics Demo](basics-demo.md): the whole system on one machine, the proxy and its dashboard, three agents behind
      a simulated firewall, Prometheus, and Grafana
    - [Network Demo](network-demo.md): a simulated WAN between the agents and the proxies, and what a far, thin, dead,
      flaky, or missing link does
    - [nginx Demo](nginx-demo.md): nginx between the agents and the proxy, its stream timeouts, its reloads, and TLS
      ended on one port
    - [Ktor Demo](ktor-demo.md): a coffee shop, a Ktor app that runs the agent in-process through the Ktor plugin
    - [Spring Boot Demo](spring-boot-demo.md): a roastery, a Spring Boot app in Java whose agent the starter starts
      from properties
    - [Plain Kotlin Demo](plain-kotlin-demo.md): a bakery's ovens, workers with no framework or HTTP server, each
      reading its metrics in-process
    - [Go Demo](go-demo.md): three food trucks, Go programs whose only way out is an HTTP proxy, each with the agent in
      a few lines of its `main`
    - [Rust Demo](rust-demo.md): three vending machines, Rust programs in other people's buildings, which prove who
      they are and move to a standby proxy by themselves

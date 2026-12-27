# Kubernetes Demo

A self-contained demo of Prometheus Proxy deployed the way a platform team would run it. It runs two
[kind](https://kind.sigs.k8s.io/) clusters on one laptop: a monitoring cluster with the proxy, its web dashboard, and
Prometheus, and a target cluster, behind the "firewall", with a set of simulated services and the agent. Both are
installed with the project's Helm charts, from [`charts/`](../../charts). It shows that the target cluster exposes
nothing, how the agent's dashboard inside it reaches you all the same, relayed through the proxy and direct through
`kubectl port-forward`, that annotating a Service is all it takes for Prometheus to scrape it, that Kubernetes replaces
a lost agent by itself, what a change to the agent's config costs next to a change to its targets, and how mutual TLS
refuses an agent without a certificate. Unlike the other demos, it needs kind, `kubectl`, and Helm as well as Docker:
see [Quick Start](#quick-start).

It follows the [nginx demo](../nginx), the [network demo](../network), and the [basics demo](../basics): those show
the dashboard, Grafana, the proxy's features, and the link through the firewall, and this one assumes them. It keeps the
same proxy and agent and shows them on Kubernetes. The website's
[Kubernetes Demo](https://prometheus-proxy.com/kubernetes-demo/) page walks through the same scenarios
with screenshots, and its [Kubernetes](https://prometheus-proxy.com/kubernetes/) page is the guide to
the deployment itself.

```
 pp-target (kind cluster, behind the "firewall"; no port mapped to the host, every Service ClusterIP)
   apps:        orders, payments, shipping (and search, in part 3): Services annotated prometheus-proxy/path
   monitoring:  targets-sync ── watches the Services ──► agent-targets ConfigMap ──► mounted in the agent's pod
                prometheus-agent (the agent chart): scrapes each Service in the cluster, and serves its dashboard
                on :8095 in its pod, which kubectl port-forward brings to localhost:8295 (./demo.sh agent-dashboard)
                    │  gRPC over mutual TLS, outbound only, across Docker's kind network
                    ▼
 pp-monitoring (kind cluster, outside the firewall)
   monitoring:  prometheus-proxy (the proxy chart) ── gRPC NodePort for the agent (agentService)
                    ▲  HTTP service discovery (/discovery) and scrapes, through the chart's Service
                Prometheus :9290 (5s scrapes, 4s timeout)        dashboard :8294        scrape port :8280
```

## Quick Start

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
make up      # creates both clusters, installs everything, and prints the screens page's URL
make tour    # walks through the guided tour below, pausing before each step
make down    # deletes both clusters
```

The first `make up` pulls the kind node image, and each new cluster pulls its images, the proxy's and Prometheus's or
the agent's and Python's, which takes a few minutes. After that, `make up` on running clusters takes under a minute.
`make down` deletes the clusters, and the images inside them, so the next `make up` needs a network connection again.
To show it without a network connection, run `make up` once beforehand and leave it running.

Then open the proxy's [screens page](https://prometheus-proxy.com/screens-page/), one browser tab that holds every
screen in the demo, each in a separate tab: the proxy's dashboard, Prometheus, and a relayed agent dashboard, which
the proxy shows through the agent's connection, in a tab named for the agent's pod and marked with a signal. `make open`
opens it, and the guided tour's links open in it: <http://localhost:8294/>

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8294/> | `KUBERNETES_DEMO_DASHBOARD_PORT` |
| Proxy dashboard | <http://localhost:8294/dashboard> | `KUBERNETES_DEMO_DASHBOARD_PORT` |
| Direct agent dashboard | <http://localhost:8295/dashboard>, while `./demo.sh agent-dashboard` runs | `KUBERNETES_DEMO_AGENT_DASHBOARD_PORT` |
| Prometheus | <http://localhost:9290> (targets at `/targets`) | `KUBERNETES_DEMO_PROMETHEUS_PORT` |
| The proxy's service discovery | <http://localhost:8280/discovery> | `KUBERNETES_DEMO_PROXY_PORT` |
| `kubectl` | `kubectl --context kind-pp-monitoring …` and `kubectl --context kind-pp-target …` | — |

Each port is the basics demo's plus 200, so the demos can run side by side. kind publishes the ports, through NodePort
Services in the monitoring cluster, when it creates `pp-monitoring`, so if one is already taken, set its variable from
the table, all but the direct agent dashboard's, for the `make up` that creates the clusters, for example
`KUBERNETES_DEMO_PROMETHEUS_PORT=9291 make up`. You set it once: every command after reads the ports back from the
running cluster, which keeps them until `make down` deletes it, and `make up` says so, before it builds anything, if a
variable asks for another. The proxy dashboard's link into Prometheus keeps the default port (`config/proxy.conf`).

Every port binds to `127.0.0.1` only. The dashboard runs without its login, so this setup is for a laptop, not for
anything shared.

The direct agent dashboard's port, 8295, isn't one kind publishes: `pp-target` publishes none, and the agent chart
leaves the dashboard off the agent's Service. `./demo.sh agent-dashboard` reaches it as the chart's notes tell an
operator to, with `kubectl --context kind-pp-target -n monitoring port-forward deploy/prometheus-agent 8295:8095`, in
the foreground. It holds the port only while it runs, on `localhost` only, and `KUBERNETES_DEMO_AGENT_DASHBOARD_PORT`
moves it without recreating a cluster. Nothing keeps it, so give it to each `./demo.sh agent-dashboard` and `make tour`,
or export it in your shell. The relayed agent dashboard needs no port: it comes through the proxy. A port-forward
reaches one pod, so once the agent's pod is replaced, as `delete-agent-pod` and `change-config` do, it fails at the next
request, with `error: lost connection to pod`: run it again. The direct agent dashboard runs without its login too.

kind adds a `kind-pp-monitoring` and a `kind-pp-target` context to your kubeconfig. `demo.sh` names the context on
every command, and puts back the context that was current when it creates a cluster.

## What's Running

| Cluster / namespace | Workload | Role |
|---|---|---|
| `pp-monitoring` / `monitoring` | `prometheus-proxy` | The proxy, from the `prometheus-proxy` chart (`values/proxy.yaml`). Its dashboard is on, service discovery tells Prometheus about every path the agent registers, and its gRPC port is a NodePort (the chart's `agentService`), for the agent in the other cluster, with mutual TLS. |
| `pp-monitoring` / `monitoring` | `prometheus` | Prometheus, from a plain Deployment (`k8s/monitoring.yaml`). Its one job finds every target through the proxy's `/discovery`, and scrapes each through the proxy, every 5s with a 4s timeout. |
| `pp-monitoring` / `monitoring` | `proxy-dashboard`, `proxy-scrape`, `prometheus` Services | The demo's NodePort Services, which kind publishes on the host's `127.0.0.1`. The chart leaves the dashboard out of its Service. |
| `pp-target` / `monitoring` | `prometheus-agent` | The agent, from the `prometheus-agent` chart (`values/agent.yaml`), named for its pod. It dials the proxy's NodePort on `pp-monitoring`'s node over mutual TLS, and its client certificate and token come from Secrets. Its one static path is its own metrics; the services come from discovery. Its dashboard is on (`dashboard.enabled`), on port 8095 in its pod only, not on its Service. |
| `pp-target` / `monitoring` | `targets-sync` | Lists and watches the Services in `apps`, and writes each annotated `prometheus-proxy/path` into the agent's targets ConfigMap, `agent-targets` (`sync/targets_sync.py`). Part of the demo, not the product. |
| `pp-target` / `apps` | `orders`, `payments`, `shipping` | The simulated services (`app/services_app.py`), one per pod, each behind a ClusterIP Service annotated `prometheus-proxy/path`. Traffic follows a 5-minute "day". |

## The Helm Installs

`make up` installs each chart with `helm upgrade --install`, and prints the command as it runs it. From
`demos/kubernetes`, with the release the docs give:

```bash
helm --kube-context kind-pp-monitoring --namespace monitoring upgrade --install prometheus-proxy \
    ../../charts/prometheus-proxy -f values/proxy.yaml --set-file config=config/proxy.conf \
    --set-string image.tag=<release> --wait --timeout 5m
helm --kube-context kind-pp-target --namespace monitoring upgrade --install prometheus-agent \
    ../../charts/prometheus-agent -f values/agent.yaml --set-file config=config/agent.conf \
    --set proxy.hostname=<pp-monitoring node's address>:<the proxy's gRPC NodePort> \
    --set-string image.tag=<release> --wait --timeout 5m
```

The proxy chart's install also gives the proxy two `env` entries, the addresses its screens page opens the agent's
dashboard and Prometheus at, and `make up-local` sets the image built from this checkout in place of a release's tag.
`values/proxy.yaml` and `values/agent.yaml` explain each value they set.

Before either install, `make up` creates the Secrets the values files name: `agent-token` in both clusters, and the
certificates for the agent's mutual TLS with the proxy, which it makes with `openssl` in `build/tls`: a CA, the proxy's
certificate, issued to the `pp-monitoring` node's address that the agent dials, and the agent's client certificate.
`proxy-tls`, in `pp-monitoring`, holds the proxy's certificate and key and the CA, which the chart's `tls.caFile` has
the proxy require an agent's certificate to be signed by; `agent-tls`, in `pp-target`, holds the agent's and the CA,
which the agent checks the proxy's against. `make down` deletes `build/tls` with the clusters.

On a cloud cluster, the proxy's `agentService` is a LoadBalancer, the chart's default, the agent's `proxy.hostname` is
its address, the certificates in the two `tls.secretName` Secrets come from your CA or from cert-manager, and the
proxy's dashboard requires a login, its password in a Secret (`dashboard.login.existingSecret`).
[Kubernetes](https://prometheus-proxy.com/kubernetes/) covers each.

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to its section under [Guided
Tour](#guided-tour).

| Part | What it shows | Why it matters |
|---|---|---|
| 1. [Two clusters, no inbound access](#1-two-clusters-no-inbound-access) | The proxy chart in one cluster, and the agent chart in another that exposes nothing | Nothing in the monitored cluster opens to the outside |
| 2. [Relayed and direct agent dashboards](#2-relayed-and-direct-agent-dashboards) | The agent's dashboard relayed through the proxy and direct through `kubectl port-forward`, and Scrape now against cluster-local URLs | The agent's view, reached without exposing anything new |
| 3. [Annotate a Service, and Prometheus scrapes it](#3-annotate-a-service-and-prometheus-scrapes-it) | An annotated Service is scraped within seconds, and leaves when the annotation does, with no restart | A team adds monitoring with one annotation |
| 4. [Kubernetes replaces a deleted agent pod](#4-kubernetes-replaces-a-deleted-agent-pod) | A deleted agent pod is replaced, and the new one registers every path again | The Deployment heals a lost agent by itself, at the cost of a scrape |
| 5. [A config change and a targets change](#5-a-config-change-and-a-targets-change) | A change to the agent's main config replaces its pod, where part 3's change of targets didn't | Why the chart keeps targets in a separate ConfigMap |
| 6. [Mutual TLS refuses an agent without a certificate](#6-mutual-tls-refuses-an-agent-without-a-certificate) | An agent with the token but no client certificate is refused during the TLS handshake | The token crosses only inside TLS, and isn't enough on its own |

## Guided Tour

`make tour` walks through these parts one step at a time. To follow them here instead, run the scenario commands
from `demos/kubernetes`; most commands print what to watch, and the ones that add, remove, or replace something, how
long it took. The times below were measured on an Apple-silicon laptop.

### 1. Two Clusters, No Inbound Access

These are the earlier demos' proxy and agent, now deployed with their Helm charts.

```bash
./demo.sh clusters        # pp-target's Services, each cluster's Helm release, and Prometheus's one job
```

- Every Service in `pp-target` is ClusterIP: nothing in it can be reached from outside, and kind maps no port of it to
  the host but its API server's, for `kubectl`. The agent opened its connection to the proxy; nothing connected in.
- `helm list` shows the proxy chart in `pp-monitoring` and the agent chart in `pp-target`: the charts the project
  ships, given nothing but a values file and a config file each, and, for the agent, the proxy's address. `make up`
  printed the two commands, which [The Helm Installs](#the-helm-installs) gives, and `values/proxy.yaml` and
  `values/agent.yaml` hold what each chart was given, mutual TLS between the agent and the proxy among it, from the
  certificates `make up` made in `build/tls`, which part 6 comes back to.
- Prometheus's config names no target in `pp-target`. Its one job asks the proxy's `/discovery` what to scrape.
- Open the proxy dashboard in the screens page, <http://localhost:8294/screens#proxy>. One agent is connected, named
  for its pod, `prometheus-agent-<hash>-<id>`, the name `kubectl` shows, with four paths: its own metrics, from its
  config, and the three services, from discovery, which the Paths view's **Src** column gives as **cfg** and
  **disc**. Prometheus's targets page shows all four up: <http://localhost:8294/screens#prometheus/targets>

### 2. Relayed and Direct Agent Dashboards

The proxy dashboard shows what the proxy sees. The agent's dashboard shows its side of the firewall. `pp-target` exposes
nothing, so the proxy shows it as a relayed agent dashboard, through the connection the agent opened from `pp-target`,
in the screens page's tab named for the agent's pod, marked with a signal (`agentScreens` in `config/proxy.conf`).

- The Paths view lists the agent's four paths, each **registered** with the proxy: `agent_metrics`, **static**, from
  its config, and the three services, **discovered**, with the cluster-local URLs the agent scrapes. Open it in the
  screens page's agent tab, which a link names by the agent's name, its pod's:
  `http://localhost:8294/screens#<pod name>`, as `./demo.sh tour` prints it.
- Select `/orders_metrics` and press Scrape now: the agent fetches its target at once, from inside `pp-target`, the
  only place its address resolves, `http://orders.apps.svc.cluster.local:8000/metrics`, and shows what came back.
- The Connection view also shows, under Discovery, the file the chart mounts from `agent-targets`,
  `/app/discovery/targets.conf`, read every 5 seconds, which part 3 changes.
- Every agent's dashboard has the same views, relayed or direct: each path's recent scrapes, and its Connection,
  Settings, and Activity views. The Ktor demo's part 2 walks through them, in
  [Relayed and Direct Agent Dashboards](https://prometheus-proxy.com/ktor-demo/#the-agents-own-dashboard), and the
  basics demo's part 9 shows how they read when the proxy goes away, in
  [A Refused Path, a Lost Proxy](https://prometheus-proxy.com/basics-demo/#an-agents-own-dashboard-shows-a-refused-path-and-a-lost-proxy).
- Keep it open through the parts that follow. Part 3's new path appears on it. Parts 4 and 5 replace the agent's pod,
  and the new pod's agent gets a new relayed agent dashboard, whose Activity view starts with only its connect and
  registrations, since the agent keeps it in memory.

The agent also serves a direct agent dashboard, on its port, which the chart's notes tell an operator to reach with
`kubectl port-forward`:

```bash
./demo.sh agent-dashboard   # in a second terminal: kubectl port-forward to the direct agent dashboard, until Ctrl-C
```

- `values/agent.yaml` turns the dashboard on with the chart's `dashboard.enabled`, and the chart leaves its port, 8095,
  off the agent's Service, so nothing new is exposed. `agent-dashboard` runs `kubectl port-forward`, which carries
  `localhost:8295` through `pp-target`'s API server to the agent's pod: only someone `kubectl` lets into the cluster can
  reach it, at <http://localhost:8295/dashboard>. The relayed agent dashboard needs neither: the agent shows its
  dashboard on a proxy with agent screens on unless `agent.dashboard.showOnProxy` is false.
- A port-forward reaches one pod, so once parts 4 and 5 replace the agent's pod, it fails at the next request: run
  `./demo.sh agent-dashboard` again to reach the new one.
- The direct agent dashboard answers even while the agent can't reach the proxy, where the relayed one can't. The
  website's [Agent Dashboard](https://prometheus-proxy.com/agent-dashboard/#direct-and-relayed-agent-dashboards) page
  compares the two.

### 3. Annotate a Service, and Prometheus Scrapes It

```bash
./demo.sh add-service     # deploys search, then its Service, annotated prometheus-proxy/path: search_metrics
```

- `add-service` deploys search and creates its Service once the pod is ready, as a team would deploy an app and then
  expose it. targets-sync sees the new Service and writes it into the agent's targets ConfigMap. The kubelet copies
  the ConfigMap into the agent's pod, the agent re-reads it, and registers the path: in the proxy's `/discovery` up to
  about 10 seconds after the Service was created, and in Prometheus up to about 10 seconds after that, at a 5-second
  discovery refresh.
- The proxy dashboard's Paths view shows `search_metrics` with source **disc**. The agent's pod is the same one, with
  no restarts: nothing restarted, and no other path missed a scrape. Beside Prometheus's targets, the path reaches one,
  then the other: <http://localhost:8294/screens#proxy/paths+prometheus/targets>
- On the agent's dashboard, `search_metrics` joins the Paths view, **discovered** and **registered**, Discovery on the
  Connection view counts four entries, and the Activity view adds a **registered** line for it.
- On a production kubelet, the delay is mostly the kubelet's. It copies a changed ConfigMap into the pods that mount
  it on its periodic sync, every `syncFrequency`, which is a minute by default; `kind/pp-target.yaml` lowers it to 5
  seconds. With the default, the same change took 63 to 74 seconds to reach a pod (six runs, in `pp-monitoring`, which
  keeps it), and with 5 seconds, 1 to 7 (six runs). The agent's re-read, every 5 seconds here, comes on top, so in
  the demo the two take about as long as each other.

```bash
./demo.sh remove-service  # removes the annotation, then deletes search once its path has gone
```

The path leaves `/discovery` 3 to 10 seconds after the annotation goes (three runs), again without a restart, and
`remove-service` then deletes search. Deleting a Service whose path is still registered would fail its scrapes until
the agent heard. The agent's Activity view adds an **unregistered** line for the path.

Prometheus's last scrape of search fails all the same. The agent lets the path go before Prometheus's next discovery
refresh drops the target, so the scrape that lands in between gets a 404 from the proxy, and `up{job="search"}` ends
at 0. The proxy logs it as `WARN Invalid path request /search_metrics`, which `make logs SERVICE=proxy` shows.

The basics demo shows dynamic discovery itself, from a file; this part shows Kubernetes driving it.

### 4. Kubernetes Replaces a Deleted Agent Pod

```bash
./demo.sh delete-agent-pod   # deletes the agent's pod; its Deployment starts another
```

- The Deployment starts a new pod at once. Its agent connects out to the proxy and registers every path again, under its
  pod's name: on the dashboard about 1.3 seconds after the delete (three runs). The old one leaves the dashboard as it
  shuts down.
- Scrapes through the proxy fail for about a second meanwhile (0.9 to 1.0 seconds in three runs), so a Prometheus
  scrape that lands in it fails, and the next succeeds. Nobody touched the agent.
- The proxy dashboard's Activity view shows the old pod's paths leaving and the new pod's arriving. In Prometheus, each
  target's `agent` label is the pod's name, so a new pod starts new series, as a `pod` label would.
- On the screens page, the old pod's agent's tab turns red, keeping its last state, and the new pod's agent gets a new
  tab, named for its pod. Its Activity view lists only its start, its connect and registrations. The proxy saw both
  pods, but each agent sees only its own: shift-click the new pod's tab to put it beside the proxy's Activity view,
  <http://localhost:8294/screens#proxy/activity>
- `./demo.sh agent-dashboard` reached the old pod, since a port-forward reaches one pod, so it fails at the next
  request after the replacement: run it again to reach the new one.

### 5. A Config Change and a Targets Change

```bash
./demo.sh change-config      # helm upgrade with config/agent-change.conf added to the agent's main config
```

- The change turns on the agent's JVM metrics. The chart renders the config into a ConfigMap and stamps the pod with
  its checksum (`checksum/config`), so the upgrade replaces the pod, and the chart's `strategy: Recreate` stops the old
  one before starting the new, since both would register the same paths.
- That's a gap: scrapes through the proxy fail for about 1.3 seconds (1.3 to 1.4 in six runs), and the new pod's agent
  is on the dashboard about 2 seconds after the upgrade began. Its `agent_metrics` now carries the JVM's metrics, so
  `count({job="prometheus-agent", __name__=~"jvm_.*|process_.*"})` in Prometheus, which found no series before, finds
  about 80 within about 10 seconds.
- Compare part 3, where the targets changed and nothing restarted. That's why the agent chart keeps its targets in a
  separate ConfigMap, which the agent re-reads in place, and its main config, which only a restart applies, apart.
- The port-forward fails at the next request here too; run `./demo.sh agent-dashboard` again. The new pod's dashboard
  is on, since `--reuse-values` keeps the chart's `dashboard.enabled` from `values/agent.yaml`.

```bash
./demo.sh restore-config     # back to config/agent.conf alone: another replacement
```

### 6. Mutual TLS Refuses an Agent without a Certificate

The agent and the proxy authenticate each other with mutual TLS: each presents a certificate signed by the demo's CA,
which `make up` created. The token crosses only inside TLS, and is no longer enough on its own.

```bash
./demo.sh agent-without-cert        # a second agent, with the token, but no client certificate
./demo.sh agent-without-cert-stop
```

- `agent-without-cert` starts a Pod beside the agent's, with its image, its config, and its token, and only `ca.pem`
  from `agent-tls`, the CA that signed the proxy's certificate: it trusts the proxy, but has no client certificate.
  The proxy's `tls.caFile` has it ask every agent for one, so it ends the handshake with a `certificate_required`
  alert before it reads any gRPC call, the token's included. The agent logs `Cannot connect to proxy ... using TLS (no
  mutual auth)`, ending with that alert, `TLSV1_ALERT_CERTIFICATE_REQUIRED`, and tries again every 3 seconds.
- The proxy dashboard still lists one agent, the chart's, and its Activity view shows nothing of `agent-without-cert`:
  the proxy refused a TLS connection, and never saw an agent. The chart's agent, which mounts all of `agent-tls`, logs
  `Connected to proxy at ... using TLS with mutual auth` (`make logs`).
- `openssl x509 -in build/tls/proxy.pem -noout -text` shows the proxy's certificate: issued by the demo's CA, to the
  `pp-monitoring` node's address the agent dials, under Subject Alternative Name, which is how the agent checks it's
  talking to the proxy. The agent's, `agent.pem`, is issued for client authentication. On a cluster of your own,
  they'd come from your CA, or from cert-manager; the website's
  [TLS Setup](https://prometheus-proxy.com/security/tls/#creating-certificates) covers making them.

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh clusters` | Shows `pp-target`'s Services, each cluster's Helm release, and Prometheus's scrape config | `kubectl get services`, `helm list`, and Prometheus's ConfigMap |
| `demo.sh add-service` / `remove-service` | Deploys the search service and then its Service, annotated `prometheus-proxy/path`; or removes the annotation and then deletes both | `kubectl apply` / `kubectl annotate ... prometheus-proxy/path-`; targets-sync rewrites the `agent-targets` ConfigMap, which the kubelet copies into the agent's pod |
| `demo.sh delete-agent-pod` | Deletes the agent's pod, and reports when its replacement registered and how long scrapes failed | `kubectl delete pod`; the agent's Deployment starts a replacement |
| `demo.sh change-config` / `restore-config` | Upgrades the agent chart with or without `config/agent-change.conf`, and reports the replacement the same way | `helm upgrade --set-file config=...`; the config's checksum on the pod template makes the Deployment replace the pod |
| `demo.sh agent-without-cert` / `agent-without-cert-stop` | Starts a second agent with the token and the CA but no client certificate, and shows the proxy refusing it; or removes it | `kubectl apply` of a Pod that mounts only `ca.pem` from `agent-tls`; the proxy's `tls.caFile` requires a client certificate |
| `demo.sh agent-dashboard` | Forwards `localhost:8295` to the direct agent dashboard, in the foreground, until Ctrl-C or the first request after the agent's pod is replaced | `kubectl port-forward deploy/prometheus-agent 8295:8095`, through `pp-target`'s API server |
| `make tour [PART=n]` | Walks through the guided tour above, from part 1 or the one given, pausing before each step |  |
| `make status` | Both clusters' pods and Services, the Helm releases, and the URLs |  |
| `make logs [SERVICE=name]` | Follows a workload's logs: `agent` (the default), `proxy`, `prometheus`, `targets-sync`, or a service |  |
| `make open` | Opens the proxy's screens page, which holds its dashboard, the agent's, and Prometheus's targets, in the browser |  |

`remove-service`, `restore-config`, and `agent-without-cert-stop` undo every scenario. For a clean slate,
`make down && make up`.

## How It's Put Together

| File | What it sets up |
|---|---|
| `kind/pp-monitoring.yaml` | The monitoring cluster: its node image, and the host ports kind publishes its NodePorts on |
| `kind/pp-target.yaml` | The target cluster: its node image, no host ports, and the kubelet's 5-second `syncFrequency` for part 3 |
| `values/proxy.yaml` | The proxy chart's values: the token's Secret, mutual TLS from `proxy-tls`, the dashboard, and a NodePort `agentService` |
| `values/agent.yaml` | The agent chart's values: the token's Secret, mutual TLS from `agent-tls`, discovery from `agent-targets` every 5 seconds, the direct agent dashboard, and `AGENT_NAME` from the pod's name |
| `config/proxy.conf` | The proxy's config, which `demo.sh` passes to the chart with `--set-file`: the dashboard, its link into Prometheus, and the screens its screens page holds, whose addresses `demo.sh` gives the proxy through the chart's `env`, and service discovery |
| `config/agent.conf` | The agent's main config: its scrape timeout, and its one static path, its own metrics |
| `config/agent-change.conf` | Part 5's change: the agent's JVM metrics, which `change-config` appends to `agent.conf` |
| `k8s/monitoring.yaml` | `pp-monitoring`'s namespace, Prometheus, and the demo's NodePort Services |
| `k8s/target.yaml` | `pp-target`'s namespaces, and targets-sync's account and RBAC |
| `k8s/targets-sync.yaml` | targets-sync's Deployment, which `demo.sh` applies once it has created the script the Deployment mounts |
| `k8s/agent-targets.yaml` | The agent's targets ConfigMap, created empty once; targets-sync owns its contents |
| `k8s/services.yaml`, `k8s/search.yaml` | The simulated services, each a Deployment and an annotated ClusterIP Service; search is part 3's |
| `prometheus/prometheus.yml` | One HTTP service discovery job against the proxy |
| `app/services_app.py` | The simulated services |
| `sync/targets_sync.py` | targets-sync |
| `Makefile` | The demo's targets: `make up`, `make up-local` (which runs the proxy and agent built from this checkout, for trying a change to them), `down`, `status`, `open`, `tour`, and `logs`, which `make help` lists, and `screenshots`, which it leaves out, since it's for maintaining the site |
| `demo.sh` | Creating and deleting the clusters, installing the charts, the scenarios, and `agent-dashboard`. Its `NEEDS_RELEASE_AFTER` is the newest release that lacks something the demo shows: until the release the docs give is later and its images are on Docker Hub, `make up` builds the proxy and agent from this checkout, as `make up-local` does, so set it to the latest release on Docker Hub when the demo comes to use something no release has yet |
| `bin/screenshots.sh` | The Kubernetes Demo page's screenshots, the proxy's screens page among them, in the dark and light themes. `make screenshots` builds and starts the demo, waits a minute so the agent's uptime reads in minutes, plays parts 1, 3, and 4, and writes them to `website/prometheus-proxy/docs/images/kubernetes-demo/` (needs Chrome, ImageMagick 7, and `cwebp`). While checking a change, `SKIP_UPTIME_WAIT=1` skips the minute, and `WAIT_SECS` sets how long each wait for a scene may take before the script fails (default 150) |

How `make up` wires the two clusters together:

- **The images.** It installs each chart with its image, `pambrose/prometheus-proxy` or `pambrose/prometheus-agent`,
  at the latest release, the version the docs give (`make site-version`), and each cluster pulls it from Docker Hub.
  `make up-local` instead builds `prometheus-proxy-demo/{proxy,agent}:local` from `etc/docker/*.Dockerfile`, as the
  other demos do, and `kind load`s the proxy's into `pp-monitoring` and the agent's into `pp-target`; the charts run
  them with `pullPolicy: Never`, and with the image's ID as a pod annotation, so a rebuilt image replaces the pod. Those
  images are built without a provenance attestation, which would give the same jars a new image ID on every build. A
  pulled release can't be loaded that way: Docker holds it for one platform, and `kind load` imports every platform.
- **The link.** The proxy chart's `agentService` is a NodePort, since kind has no load balancer. `demo.sh` reads its
  port, and `pp-monitoring`'s node address on Docker's `kind` network, which both clusters' nodes are on, and installs
  the agent chart with `--set proxy.hostname=<address>:<port>`. A real target cluster would dial a load balancer or an
  ingress instead.
- **The token.** A random token, in an `agent-token` Secret in each cluster's `monitoring` namespace, which both charts
  read (`agentToken.existingSecret`). `make up` keeps the one either cluster already has.
- **The certificates.** A CA and two certificates, which `make up` makes with `openssl` (OpenSSL or macOS's LibreSSL)
  in `build/tls`, its keys readable by you alone, and keeps: the proxy's, and the agent's, for client authentication.
  It issues one again, with a new key, when it's within 30 days of its end or doesn't pair with its key, and the
  proxy's also when the `pp-monitoring` node's address changes; a CA near its end is made again with both. It puts
  them in the `proxy-tls` and `agent-tls` Secrets, which the charts mount (`tls.secretName`), and restarts a side whose
  Secret changed, since each reads its certificates only at startup.
- **The targets.** targets-sync may list and watch the Services in `apps`, and get and update the one ConfigMap,
  `agent-targets`, and nothing else. A create can't be limited to one name, so `make up` creates the ConfigMap, empty,
  and never applies it again. The demo owns it, not the chart (`discovery.existingConfigMap`), so a `helm upgrade`
  doesn't put back an old list. A Service's `prometheus-proxy/port` and `prometheus-proxy/metrics-path` annotations
  choose another port or path; the defaults are its first port and `/metrics`.
- **Changes.** Each `make up` upgrades both releases, restarts Prometheus if its config changed, and restarts
  targets-sync or the services if their script did. Helm 3 and 4 both run it: `demo.sh` uses only flags both have, and
  changes the charts' objects only through `helm`.

targets-sync stands in for a discovery source that reads Kubernetes itself. The agent's discovery reads a file; a
source in the agent that watched Services directly would replace the script, the ConfigMap, and the kubelet's delay.

From the repository root, `make check-rules` validates `prometheus/prometheus.yml` with promtool, `ConfigFileKeysTest`
checks every key in `config/*.conf` against `config/config.conf`, and that each file loads as the proxy or agent loads
it, and `CiHygieneTest` checks that every image in `k8s/` and `kind/` is pinned by digest, and that Prometheus is the
`Makefile`'s `PROMETHEUS_IMAGE`. Dependabot updates the Python image in `k8s/`. The kind node image moves with the kind
release it was built for, by hand: take the image and digest that release's notes give, in both `kind/` files, and
raise `MIN_KIND_VERSION` in `demo.sh` to match.

## Two Replicas of the Agent

The agent chart's `replicaCount` can run more than one agent pod, each registering the same paths, which the proxy
accepts with `agent.consolidated = true`. The demo keeps one, because two give Prometheus every series twice. With two
consolidated replicas, a scrape through the proxy goes to both agents and the proxy joins their answers. Both scraped
the same Service, so each of its series appears twice in what Prometheus gets. Prometheus keeps the first sample and
drops the second, logging `Error on ingesting samples with different value but same timestamp` for each target on
every scrape, and counting them in `prometheus_target_scrapes_sample_duplicate_timestamp_total` (115 in the first 40
seconds here). `up` stays 1, and each service is scraped twice as often. The agents' own metrics don't collide, since
each carries its `launch_id`. One agent per cluster, which Kubernetes replaces in about a second (part 4), avoids it.

## Troubleshooting

- **`make up` fails creating `pp-monitoring` with a port in use**: another service holds 8294, 9290, or 8280, and not
  another demo, since none of them uses those ports. Move it with the variables above, then `make down && make up`.
- **`make up` says a port differs**: a variable asks for a port other than the one the running `pp-monitoring` was
  created with. Unset it to keep the cluster's port, or `make down` first to move it.
- **The dashboard shows no agent**: `make logs` shows the agent's log, and `make status` both clusters' pods. The
  agent reaches the proxy through `pp-monitoring`'s node address, which changes if Docker restarts the node:
  `make up` installs the agent with the current one, and issues the proxy a certificate for it.
- **A Service doesn't appear**: `make logs SERVICE=targets-sync` shows what it wrote, and why it skipped a Service.
- **kind or Helm is too old**: `demo.sh` needs kind 0.33.0 or later, for its node image, and Helm 3 or 4.
- **`./demo.sh agent-dashboard` stops with `lost connection to pod`**: the agent's pod was replaced; run it again. If
  it can't listen on 8295, another program holds it: set `KUBERNETES_DEMO_AGENT_DASHBOARD_PORT`. If it says the
  dashboard is off, the agent was installed before the demo turned it on: `make up` upgrades it.
- The proxy logs a warning at startup that the dashboard has no authentication and listens on all interfaces, which its
  NodePort Service needs. It's expected here: every published port binds to `127.0.0.1`. The direct agent dashboard has
  no login either, but the chart has it listen on its pod's loopback, where only `kubectl port-forward` reaches it, so
  the agent doesn't warn about it.

## The Other Demos

In the order the website's [Demos](https://prometheus-proxy.com/demos/) page gives them:

- [Basics demo](../basics): the whole system on one machine, the proxy and its dashboard, three agents behind a
  simulated firewall, Prometheus, and Grafana
- [Network demo](../network): a simulated WAN between the agents and the proxies, and what a far, thin, dead, flaky, or
  missing link does
- [nginx demo](../nginx): nginx between the agents and the proxy, its stream timeouts, its reloads, and TLS ended on one
  port
- [Ktor demo](../ktor): a coffee shop, a Ktor app that runs the agent in-process through the Ktor plugin
- [Spring Boot demo](../spring-boot): a roastery, a Spring Boot app in Java whose agent the starter starts from
  properties
- [Plain Kotlin demo](../plain-kotlin): a bakery's ovens, workers with no framework or HTTP server, each reading its
  metrics in-process
- [Go demo](../go): three food trucks, Go programs whose only way out is an HTTP proxy, each with the agent in a few
  lines of its `main`
- [Rust demo](../rust): three vending machines, Rust programs in other people's buildings, which prove who they are and
  move to a standby proxy by themselves

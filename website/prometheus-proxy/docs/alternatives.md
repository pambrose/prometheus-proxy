---
icon: lucide/scale
description: >-
  How Prometheus Proxy compares with PushProx, which also lets Prometheus pull through a firewall, with tunnels such as
  Cloudflare Tunnel, Tailscale, ngrok, and frp, with pushing metrics out through Prometheus's agent mode, vmagent, or
  the Pushgateway, and with scraping through a Kubernetes API server.
---

# Alternatives

Prometheus Proxy is one way to get metrics from behind a firewall to a Prometheus server outside it. This page compares
it with [PushProx](https://github.com/prometheus-community/PushProx), which also keeps Prometheus pulling; with
tunnels, which carry Prometheus's scrapes along with any other traffic their rules allow; with the ways that push
metrics out instead; and with scraping through a Kubernetes API server. Each fits some setups well, and the sections
below say which.

## PushProx

PushProx, a prometheus-community project that Prometheus's [guide](https://prometheus.io/docs/practices/pushing/)
suggests for a firewall or NAT, works on the same idea: a client inside the firewall connects out to a proxy outside it,
and Prometheus scrapes through the proxy. How the two do it differs in almost every respect. What this section says
about PushProx comes from its README and source, as of its 0.2.0 release.

### How They Work

- **Prometheus Proxy.** The agent opens a gRPC connection to the proxy, over HTTP/2, keeps it open, and registers its
  paths on it. Prometheus scrapes `http://proxy:8080/<path>`, the proxy sends the scrape down the agent's connection,
  and the agent scrapes the URL it has for that path and sends back the result (see [Architecture](architecture.md)).
- **PushProx.** The client polls the proxy over plain HTTP. It sends a request to the proxy's `/poll`, which the proxy
  holds until a scrape comes for that client; the client then makes the scrape and posts the result to `/push`.
  Prometheus sends its scrapes to the proxy as an HTTP proxy, with `proxy_url`, so each target keeps its real
  `host:port`.

### Side by Side

The table calls PushProx's client an agent, the part it plays.

|  | Prometheus Proxy | PushProx |
|:--|:--|:--|
| **Link to the proxy** | gRPC streams over HTTP/2, held open | An HTTP long-poll for each scrape |
| **Prometheus's targets** | The proxy's paths, so `instance` is the proxy's address unless you relabel it, for example from the [discovery labels](service-discovery.md#labels) | The real hosts, through each job's `proxy_url`, so targets and `instance` labels stay as they are |
| **What one agent scrapes** | Any URL it can reach, so one agent can serve a whole network segment | One host name, its `--fqdn`, on any port, so each host runs a client |
| **Per-target setup** | A path for each target, in the agent's config or [watched file](configuration/agent.md#dynamic-target-discovery) | None: Prometheus names the targets, as without a proxy |
| **Inside your app** | Runs in a [JVM app](embedded-agent.md) or a [Go program](go-agent.md) and reads its metrics in-process, so the app needs no `/metrics` endpoint | No |
| **TLS** | TLS and mutual TLS on the agent port, with certificates from files or PEM text ([TLS Setup](security/tls.md)) | The proxy serves plain HTTP; the client can present a certificate |
| **Prometheus to the proxy** | Plain HTTP with no authentication, so keep the port to Prometheus ([Scrape Port Access](security/index.md#scrape-port-access)) | Plain HTTP with no authentication |
| **Agent authentication** | [Per-agent identities](security/index.md#per-agent-identities-and-path-authorization), each allowed only the paths its globs match | None; its README suggests a reverse proxy in front |
| **What a scrape can reach** | The URLs the agent's paths name, with any query string the scraper adds | Any port on the client's host, which its README warns of |
| **Limits on agents** | Caps on message size, scrapes in flight, and the memory that paths and results hold, with a share of each per identity, so no one identity can exhaust the proxy ([Isolation between Agents](security/index.md#isolation-between-agents)) | None beyond a cap on scrape timeouts |
| **Redundancy** | [Failover](configuration/agent.md#proxy-failover) across an ordered list of proxies, and several agents serving one path in [consolidated mode](advanced.md#consolidated-mode) | One proxy URL for each client |
| **Large responses** | Gzipped and sent in [chunks](architecture.md#chunking), up to a size limit | One HTTP body, which the proxy reads into memory whole, with no size limit |
| **Filtering** | The agent [drops unwanted metric families](configuration/agent.md#metric-filtering) before they cross the link | No |
| **Networks in between** | HTTP/2 end to end, as through [nginx](advanced.md#nginx-reverse-proxy), a cloud load balancer, or [an HTTP proxy's tunnel](configuration/agent.md#going-out-through-an-http-proxy), which `HTTPS_PROXY` names; keepalives hold a quiet stream open | Plain HTTP, through anything; the client honors `HTTP_PROXY` and `HTTPS_PROXY` |
| **Target discovery** | An [HTTP SD endpoint](service-discovery.md) with each path's labels, and agents that add and drop paths from a [watched file](configuration/agent.md#dynamic-target-discovery) | `/clients`, a list of its clients that Prometheus's `http_sd_configs` reads, without labels |
| **Visibility** | [Dashboards](dashboards/index.md), a [screens page](screens-page.md), [metrics](monitoring.md) and Grafana dashboards, and [Zipkin tracing](advanced.md#zipkin-tracing) | A few metrics on each side |
| **Runtime** | Java 17 or later, or the Docker images and [Helm charts](kubernetes.md); an agent [in a Go program](go-agent.md) needs neither | Small Go binaries |

### Choosing between Them

PushProx fits well when:

- The targets are exporters on their own hosts, such as node_exporter, behind NAT.
- Prometheus's targets and `instance` labels should stay as they are, found by its own service discovery.
- The only way out is through a middlebox that passes plain HTTP requests but neither HTTP/2 nor a `CONNECT` tunnel, as
  a proxy that inspects TLS may not.
- A small binary matters more than features.
- The network between the client and the proxy is trusted, or a reverse proxy of your own adds TLS and authentication.

Prometheus Proxy fits well when:

- The link crosses a network you don't trust, and each agent needs mutual TLS and its own identity.
- One agent should serve a whole network segment rather than one host.
- JVM apps or Go programs have no metrics port, and the agent can run inside them.
- Scrapes need failover across proxies, or redundant agents.
- Many teams share one proxy, or you want to see in a dashboard which agent serves what.

What Prometheus Proxy costs:

- **Prometheus's configs change.** Scrapes go to the proxy's paths, so keeping each target's own `instance` label
  takes relabeling.
- **Each target needs a path.** It's listed in the agent's config or watched file, so Prometheus's own service
  discovery, of a cloud API, Consul, or DNS, can't name the targets behind an agent, as it can through PushProx or a
  tunnel.
- **A JVM's memory and startup time,** for the proxy and a standalone agent, where PushProx's binaries are small. An
  agent [in a Go program](go-agent.md) adds no JVM, but serves only that program's metrics.
- **HTTP/2 end to end.** PushProx's plain HTTP gets through more middleboxes.

## Tunnels

A tunnel's client also connects out from inside the network, so nothing there listens for Prometheus, but a tunnel
carries whatever traffic its rules allow, not just scrapes. Prometheus scrapes each target by a name or address the
tunnel gives it, so its scrape configs name the targets, not proxy paths.

### Cloudflare Tunnel

[Cloudflare Tunnel](https://developers.cloudflare.com/tunnel/)'s `cloudflared` keeps outbound connections to
Cloudflare's network open and maps public host names to local services, many of them on one tunnel. Every request
passes through Cloudflare. To keep a metrics host name from being open to anyone, put it behind a Cloudflare Access
application whose Service Auth policy admits a
[service token](https://developers.cloudflare.com/cloudflare-one/access-controls/service-credentials/service-tokens/),
which Prometheus sends as
the `CF-Access-Client-Id` and `CF-Access-Client-Secret` headers, with its scrape config's `http_headers`.

### Tailscale

[Tailscale](https://tailscale.com/docs/concepts/what-is-tailscale) joins machines in a WireGuard mesh, peer to peer
through NAT, falling back to relays when two peers can't connect directly. Tailscale's coordination server manages the
mesh; [Headscale](https://github.com/juanfont/headscale), an open-source one you host yourself, can take its place,
though it isn't a Tailscale project. A Prometheus server on the mesh scrapes each target by its name or address there, a
[subnet router](https://tailscale.com/docs/features/subnet-routers) reaches machines that don't run Tailscale, and
[ACLs or grants](https://tailscale.com/docs/features/access-control/grants) decide which machines may reach which ports.

### ngrok

[ngrok](https://ngrok.com/docs/start)'s agent puts a local service on a public URL through ngrok's cloud, a paid service
with a free tier. Its [traffic policies](https://ngrok.com/docs/gateway/traffic-policy) can require basic auth, OAuth or
OIDC, a JWT, or particular IP addresses before a request reaches the agent; Prometheus can send basic auth or a bearer
token.

### Self-Hosted Tunnels

[frp](https://github.com/fatedier/frp), [Chisel](https://github.com/jpillora/chisel), and [inlets](https://inlets.dev/)
need no vendor's service: the client inside connects out to a server you run outside, which exposes services the client
can reach.

- **frp**'s client, `frpc`, connects to its server, `frps`, and proxies TCP, UDP, HTTP, and HTTPS, authenticated by a
  token or OIDC.
- **Chisel** tunnels TCP and UDP over HTTP, secured with SSH, and its reverse remotes (`R:`) expose a client's port on
  the server.
- **inlets**, a commercial product, tunnels HTTP and TCP over a websocket.

A VPN or an SSH reverse tunnel does the same with tools you may already run. A firewall rule that lets Prometheus in
needs no tunnel, but opens an inbound port.

### How Tunnels Compare

Tunnels fit well when:

- Prometheus should scrape the targets by their own names, not proxy paths.
- A tunnel or VPN already runs, and its rules can be limited to the metrics ports.

Prometheus Proxy fits well when:

- **Only scrapes should cross.** An agent carries scrapes of its paths and nothing else, where a tunnel carries
  whatever its rules allow.
- **No vendor's service should be involved.** Cloudflare and ngrok carry every request, and Tailscale's coordination
  server, unless you run Headscale, decides which machines join the mesh, though it never sees their traffic.
  Prometheus Proxy, like the self-hosted tunnels, runs only on your machines.
- **You want the agent's side of each scrape.** Prometheus's targets page shows each scrape's health either way, but
  a tunnel doesn't know what a scrape is. The proxy's [dashboard](web-dashboard.md) shows which agent serves each path,
  its target URL, paths the proxy refused, and each path's recent scrapes.
- **Less should cross the link.** An agent [drops unwanted metric families](configuration/agent.md#metric-filtering)
  before they cross it.
- **Many teams share one proxy,** each with its own
  [identity](security/index.md#per-agent-identities-and-path-authorization), limited to its paths.

## Pushing Metrics Out

### Prometheus in Agent Mode

A Prometheus server in [agent mode](https://prometheus.io/blog/2021/11/16/agent/), or a collector such as
[vmagent](https://docs.victoriametrics.com/victoriametrics/vmagent/), Grafana Alloy, or the OpenTelemetry Collector,
runs inside the network, scrapes the targets itself, and sends the samples out with remote write to a server that
takes them: Prometheus with its remote-write receiver on, or a store such as VictoriaMetrics, Mimir, or Thanos. Its
connection is outbound only, as a Prometheus Proxy agent's is. Prometheus in agent mode and vmagent buffer samples on
disk while the link is down (vmagent at `-remoteWrite.tmpDataPath`), so a short outage loses no data, where a scrape
through Prometheus Proxy fails until its agent reconnects.

The costs: a Prometheus or collector to run in each network, with the scrape configs there rather than in one place;
the central server takes what it's sent, on the inner server's schedule, so a broken link shows as data that stops
coming rather than as failed scrapes; and the receiving end has to accept remote write. An inner Prometheus you
already run can also be federated through Prometheus Proxy: its [`/federate`](advanced.md#prometheus-federation)
endpoint can be an agent's path.

### Pushgateway

The [Pushgateway](https://github.com/prometheus/pushgateway) is for batch jobs that end before Prometheus could scrape
them: a job pushes its results, and Prometheus scrapes the gateway. Prometheus's guide,
[When to Use the Pushgateway](https://prometheus.io/docs/practices/pushing/), says its only valid use is usually
capturing the outcome of a service-level batch job, not general metrics collection. It keeps every series it's sent
until someone deletes it, so a service that's gone still looks present, and Prometheus's `up` describes the gateway,
not each service. A Pushgateway inside the firewall can still serve batch jobs there: an agent path whose URL is the
gateway's `/metrics` serves it through the proxy, and Prometheus scrapes that path with `honor_labels: true`, as it
does any Pushgateway.

## Scraping through a Kubernetes API Server

Prometheus can scrape another cluster's pods through that cluster's API server, which proxies a request to a pod's
port at `/api/v1/namespaces/<namespace>/pods/<pod>:<port>/proxy/<path>`. A `kubernetes_sd_configs` entry with the
cluster's `api_server` finds the pods, and relabeling points each target's `__address__` at the API server and its
`__metrics_path__` at the pod's proxy path. It needs nothing installed in the cluster, and the cluster's RBAC grants
Prometheus its access.

The costs: Prometheus has to reach the API server, which the firewall may not allow, the case Prometheus Proxy is for;
every scrape adds to the API server's work; the `pods/proxy` access it needs reaches any port of the pods its role
covers, not only their metrics; and it works only for Kubernetes.

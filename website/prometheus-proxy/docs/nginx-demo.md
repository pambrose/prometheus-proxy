---
icon: lucide/shuffle
description: >-
  A demo that puts nginx in front of the proxy, ending the agents' TLS, and shows what its stream timeouts and reloads
  do to connected agents, and what the dashboard needs behind it.
---

# nginx Demo

The [Basics Demo](basics-demo.md) and the [Network Demo](network-demo.md) connect the agents straight to the proxy.
This third demo puts [nginx](https://nginx.org/) between them, as the reverse proxy many sites put in front of a
service to end its TLS on one port, and in front of the proxy's dashboard. It shows what nginx's stream timeouts do to
an agent from before the proxy's stream keepalives, a stream timeout shorter than the keepalive, why a reload of nginx
doesn't reach an agent that's connected, and what nginx has to pass on for the dashboard's live updates. Every
screenshot on this page comes from it. [nginx Reverse Proxy](advanced.md#nginx-reverse-proxy) is the guide to the
same setup.

``` mermaid
%%{init: {'flowchart': {'curve': 'linear'}}}%%
graph TB
  accTitle: The nginx Demo's containers
  accDescr {
    Outside the firewall, Prometheus on port 9590 discovers and scrapes paths through the proxy, dashboard 8594.
    nginx ends TLS on port 443 and passes the agents' gRPC to the proxy in plaintext, and HTTP to it, including a
    browser's dashboard requests on 8590. Inside the firewall, agent-current, dashboard 8595, and agent-legacy,
    release 4.6.0, connect to nginx over gRPC with TLS and fetch metrics over HTTP from nginx-app's simulated
    services.
  }
  P[Prometheus :9590] -->|discovery and scrapes| Proxy[Proxy, dashboard :8594]
  Browser[Browser] -->|dashboard :8590| Nginx
  %% Each agent connects out to nginx, and nginx to the proxy, so each edge's arrowhead points toward the proxy. Each
  %% is written from the upper end, which keeps the lower end below it, as a two-way edge whose other arrowhead
  %% linkStyle takes off. Written from the lower end, an edge needed an invisible link to keep that order, and the
  %% layout bent it around the link.
  Proxy <-->|gRPC, plaintext| Nginx[nginx: TLS on 443]
  Proxy <-->|HTTP| Nginx
  Nginx <-->|gRPC over TLS| Current[agent-current, dashboard :8595]
  Nginx <-->|gRPC over TLS| Legacy[agent-legacy, release 4.6.0]
  Current -->|HTTP fetch| App[nginx-app: simulated services]
  Legacy -->|HTTP fetch| App
  linkStyle 2,3,4,5 marker-end:none

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge. Mermaid's subGraphTitleMargin moved the titles down without growing the zones, and moved the
  %% edges' labels onto their arrowheads.
  subgraph Outside ["<br>Outside Firewall"]
    P
    Proxy
    Nginx
    Browser
  end

  %% The firewall class draws this zone's edge, the firewall, in the accent, and product the proxy's and the agents'
  %% boxes, as on the home page (javascripts/diagrams.js).
  subgraph Inside ["<br>Inside Firewall"]
    Current
    Legacy
    App
  end
  class Inside firewall
  class Proxy,Current,Legacy product
```

## Running It

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, GNU
`make`, and `curl`, as the [Demos](demos/index.md) page says.

`make up` runs the latest release's proxy and agent images, from Docker Hub, and agent-legacy's 4.6.0 agent. Until a
release with everything the demo shows is on Docker Hub, it builds the proxy and agent-current's agent from the checkout
instead, which needs a JDK 17 or later, as `make up-local` always does.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists its
targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/nginx
make up      # pulls the images, starts everything, prints the screens page's URL
make tour    # walks through the guided tour, pausing before each step
make down    # stops it and removes its containers and network
```

The first `make up` pulls the proxy, agent, nginx, Prometheus, and Python images, which takes a few minutes. After that
it starts in under a minute, and runs without a network connection.

Then open the proxy's [screens page](screens-page.md#screens), <http://localhost:8594/>, one browser tab that holds
every screen in the demo, each in a separate tab: the proxy's dashboard, the same dashboard through nginx, Prometheus,
and agent-current's relayed agent dashboard, marked with a signal, which the proxy shows through the agent's gRPC
connection, and so through nginx ([relayed agent dashboards](screens-page.md#agent-screens)). `make open` opens it, and
the tour's links open in it.

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8594/> | `NGINX_DEMO_DASHBOARD_PORT` |
| Proxy dashboard | <http://localhost:8594/dashboard> (its history at `/activity`) | `NGINX_DEMO_DASHBOARD_PORT` |
| The proxy dashboard, through nginx | <http://localhost:8590/dashboard> | `NGINX_DEMO_NGINX_PORT` |
| agent-current's direct dashboard | <http://localhost:8595/dashboard> (its connection at `/connection`, its history at `/activity`) | `NGINX_DEMO_AGENT_DASHBOARD_PORT` |
| Prometheus | <http://localhost:9590> | `NGINX_DEMO_PROMETHEUS_PORT` |
| The proxy's service discovery | <http://localhost:8580/discovery> | `NGINX_DEMO_PROXY_PORT` |

Each port is the [Basics Demo](basics-demo.md)'s plus 500, so the demos can run side by side. If a port is already
taken, set its variable from the table for `make up`, for example `NGINX_DEMO_PROMETHEUS_PORT=9591 make up`. `make up`
saves it in `docker/.env`, which every later command and docker compose read, so you set it once; delete its line there
to go back to the default. The proxy dashboard's link into Prometheus keeps the default port (`config/proxy.conf`).

Every port binds to `127.0.0.1` only. The dashboards run without their login, so this setup is for a laptop, not for
anything shared.

## What's Running

| Service | Role |
|---|---|
| `proxy` | The proxy, outside the firewall, with its [transport filter](configuration/proxy.md#transport-filter) off, as it must be behind a reverse proxy, its dashboard and [service discovery](service-discovery.md) on, and an identity for each agent. |
| `nginx` | The agents' entrance, TLS on port 443 with the repository's test certificate, which passes their gRPC calls to the proxy's agent port, and the dashboard's entrance, on port 8590. The scenarios swap each entrance's config and reload nginx. |
| `agent-current` | An agent of this release, beside a web storefront. It and the proxy send a keepalive on each stream between them after 30 seconds of quiet. Its [direct dashboard](agent-dashboard.md) is on, on port 8595. |
| `agent-legacy` | An agent of release 4.6.0, beside a warehouse, from before the stream keepalives, to show what an agent without them goes through behind nginx. It has no dashboard, which came later. |
| `nginx-app` | The simulated services, with small metrics. |
| `prometheus` | Scrapes both agents' paths through the proxy every 5 seconds, and the proxy's own metrics directly. |

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to where this page covers it.

| Part | What it shows | Why it matters |
|---|---|---|
| 1. [Two agents through nginx, over TLS](#two-agents-reach-the-proxy-through-nginx-over-tls) | nginx ends the agents' TLS and passes their gRPC calls on; each agent has a separate token | The usual way to put a service behind one TLS endpoint, and what nginx needs for it |
| 2. [A 4.6.0 agent cut off every minute](#nginxs-stream-timeouts-cut-off-an-agent-from-460-every-minute) | An agent without stream keepalives is cut off every minute, beside one that has them; longer timeouts fix it | What you see behind nginx with a proxy or agent from 4.6.0 or earlier, and the fix short of upgrading |
| 3. [A shorter timeout, and a reload](#a-shorter-stream-timeout-and-a-reload-that-doesnt-reach-connected-agents) | A timeout under the 30-second keepalive cuts agents off, and a reload doesn't reach connected ones | How to set `streamKeepAliveSecs` under a load balancer's idle timeout, and make a reload apply |
| 4. [The dashboard behind nginx](#the-dashboard-behind-nginx) | A plain `proxy_pass` breaks the dashboard's live updates, and two settings fix it | What an nginx in front of the dashboard has to pass on |

## Scenarios

`./demo.sh reset` puts nginx and the proxy back as `make up` starts them.

### Two Agents through nginx, over TLS { #two-agents-reach-the-proxy-through-nginx-over-tls }

Each agent dials nginx at `nginx.test.google.fr:443` over TLS, and checks nginx's certificate against that name: the
certificate names `*.test.google.fr`, and the agent trusts the CA that signed it,
`agent.tls.trustCertCollectionFilePath`. nginx ends the TLS and passes each gRPC call to the proxy's agent port,
which only nginx can reach.

<figure markdown="span">
  ![The proxy dashboard, with both agents at the address Unknown](images/nginx-demo/agents.webp#only-dark){ loading=lazy }
  ![The proxy dashboard, with both agents at the address Unknown](images/nginx-demo/agents-light.webp#only-light){ loading=lazy }
  <figcaption>Behind nginx, the proxy lists each agent at the address Unknown, and by the identity its token names</figcaption>
</figure>

nginx relays each agent's calls over connections of its own, so the proxy can't watch an agent's connection, as its
transport filter does, and both the proxy and the agents turn the filter off. The proxy then learns an agent has gone
when the agent's stream of scrape requests ends, and ties each agent's calls to the identity its token names, so each
agent has a separate token.

```bash
./demo.sh nginx-log      # the last gRPC calls nginx passed to the proxy, by agent
```

An agent connects with three calls, `connectAgentWithTransportFilterDisabled`, `registerAgent`, and `registerPath` for
each path, and then keeps its streams open, which nginx logs only when they end: six for an agent of this release, two
of them for its relayed dashboard, and three for one of 4.6.0.

nginx counts all an agent sends on a stream as one request body, and stops a body at `client_max_body_size`, 1 MB by
default. A stream of results stays open while the agent is connected, so behind nginx's default, every agent is cut off
with 413 each time its results add up to a megabyte. Every entrance in the demo turns the limit off with
`client_max_body_size 0`, as any nginx in front of the proxy needs; see
[nginx Reverse Proxy](advanced.md#nginx-reverse-proxy).

### A 4.6.0 Agent Cut Off Every Minute { #nginxs-stream-timeouts-cut-off-an-agent-from-460-every-minute }

This part is for you if the proxy or any agent you run behind nginx, or another reverse proxy, is on 4.6.0 or earlier,
as happens while you upgrade one before the other: keepalives flow only when both ends are newer, so such a pair goes
without them. What you'd see is an agent that drops about once a minute, even while it's scraped, and scrapes that fail
now and then while it reconnects. agent-legacy shows that, and agent-current, behind the same nginx, shows the
keepalives preventing it.

nginx closes a stream that carries nothing for 60 seconds: its `grpc_read_timeout` covers the streams the proxy sends
on, scrape requests and path notices, and `client_body_timeout` the streams the agent sends results on. An agent's
stream for results sent in chunks carries something only when a result is over 32 KB gzipped, so it's quiet even while
Prometheus scrapes the agent every 5 seconds.

<figure markdown="span">
  ![The proxy's Activity view, with agent-legacy disconnecting every minute](images/nginx-demo/legacy-cut.webp#only-dark){ loading=lazy }
  ![The proxy's Activity view, with agent-legacy disconnecting every minute](images/nginx-demo/legacy-cut-light.webp#only-light){ loading=lazy }
  <figcaption>agent-legacy disconnects about once a minute, its stream ended by nginx; agent-current doesn't</figcaption>
</figure>

agent-current and the proxy send a keepalive on each stream after 30 seconds of quiet. agent-legacy predates them, and
the proxy, seeing it doesn't take them, sends it none, so nginx cuts it off every minute, and a scrape that lands while
it reconnects fails: `up{job="warehouse"}` dips to 0 now and then, and
`increase(proxy_agent_disconnects_total{reason="stream_terminated"}[1m])` climbs to about 1. The screens page shows
the proxy's Activity view beside that graph: <http://localhost:8594/screens#proxy/activity+prometheus>

```bash
./demo.sh nginx-long-timeouts   # raises both timeouts to a day, and reloads nginx
```

agent-legacy is cut off once more, by the worker it's on, which keeps the old timeouts, then reconnects to a new worker
under the day-long ones and stays connected. For an agent or a proxy from 4.6.0 or earlier, raising both timeouts is
the fix short of [upgrading both](upgrading.md#versions-that-work-together).

### A Shorter Timeout, and a Reload { #a-shorter-stream-timeout-and-a-reload-that-doesnt-reach-connected-agents }

Some load balancers close a quiet connection sooner than nginx's 60 seconds.

```bash
./demo.sh nginx-short-timeouts     # both timeouts cut to 20 seconds, and a reload: agent-current isn't cut off
./demo.sh nginx-workers            # the old workers, shutting down, that hold the agents' connections
./demo.sh nginx-shutdown-timeout   # worker_shutdown_timeout 10s, and a restart of nginx
```

A reload is how nginx takes a new config without dropping a connection: it starts new workers under the new config,
and tells the old ones to take no new connections and to exit once the ones they have end. An old worker keeps those
connections under the config they opened with, and an agent's connection, whose streams the keepalives keep open,
doesn't end. So the 20-second timeouts don't reach agent-current, and each reload leaves more old workers.
`worker_shutdown_timeout` has an old worker close the connections it still has after 10 seconds. A worker takes it
from the config it started with, so it covers the reloads after it's in place, and a restart brings it in. Then a
reload reaches every agent within 10 seconds, at the cost of one reconnect each.

<figure markdown="span">
  ![agent-current's Activity view, cut off every 20 seconds](images/nginx-demo/short-timeouts.webp#only-dark){ loading=lazy }
  ![agent-current's Activity view, cut off every 20 seconds](images/nginx-demo/short-timeouts-light.webp#only-light){ loading=lazy }
  <figcaption>Under 20-second timeouts, agent-current is cut off about every 20 seconds, before its keepalive comes</figcaption>
</figure>

Under the 20-second timeouts, agent-current is cut off about every 20 seconds. Two of its streams go quiet for 20
seconds before their keepalives come, at 30: its stream for results in chunks, which nginx ends with 408, from
`client_body_timeout`, and the proxy's stream of path notices to it, which nginx ends with 504, from
`grpc_read_timeout`. A disconnect's reason is that of whichever stream the agent sees end first: usually
`RST_STREAM closed stream`, which is how it sees the 408, and now and then `HTTP status code 504`. Its Activity view
shows each one:
<http://localhost:8594/screens#agent-current/activity>

```bash
./demo.sh keepalive 10   # the proxy recreated with a keepalive interval of 10 seconds
./demo.sh reset
```

The proxy sets the interval for both directions, `proxy.internal.streamKeepAliveSecs`: it uses it on the streams it
sends on, and gives it to each agent as it registers. At 10 seconds, agent-current logs `Sending stream keepalives to
proxy nginx.test.google.fr after 10s without a result`, and stays connected, while agent-legacy, which sends none, is
still cut off. The screens page shows agent-current's Activity view beside the proxy's:
<http://localhost:8594/screens#agent-current/activity+proxy/activity>

<figure markdown="span">
  ![agent-current's Activity view beside the proxy's, after the proxy's recreate with a 10-second keepalive](images/nginx-demo/screens.webp#only-dark){ loading=lazy }
  ![agent-current's Activity view beside the proxy's, after the proxy's recreate with a 10-second keepalive](images/nginx-demo/screens-light.webp#only-light){ loading=lazy }
  <figcaption>The proxy's screens page: agent-current stays connected to the new proxy, which still sees agent-legacy cut off</figcaption>
</figure>

Keep the interval under the shortest idle timeout between the agents and the proxy.

### The Dashboard behind nginx

The proxy's dashboard updates live over a WebSocket, which a reverse proxy has to pass on. Open the dashboard through
nginx beside the one reached directly: <http://localhost:8594/screens#through-nginx+proxy>

<figure markdown="span">
  ![The dashboard through nginx, its live indicator reading reconnecting, beside the one reached directly, live](images/nginx-demo/dashboard-reconnecting.webp#only-dark){ loading=lazy }
  ![The dashboard through nginx, its live indicator reading reconnecting, beside the one reached directly, live](images/nginx-demo/dashboard-reconnecting-light.webp#only-light){ loading=lazy }
  <figcaption>Through a plain proxy_pass, the page loads, but its live indicator stays on reconnecting, while the dashboard reached directly is live</figcaption>
</figure>

A plain `proxy_pass` passes each request as HTTP/1.0 and drops the `Upgrade` and `Connection` headers, so the
dashboard can't take the WebSocket handshake, and answers 400.

```bash
./demo.sh dashboard-upgrade   # passes the WebSocket handshake's headers, over HTTP/1.1
./demo.sh dashboard-host      # passes the browser's Host header and address too
```

With the headers, the dashboard still refuses the WebSocket, now with 403: the `Host` nginx passes is the upstream's
name, `proxy:8094`, while the browser's `Origin` names `localhost:8590`, and the dashboard takes a WebSocket, and any
POST, only from a page of its own. The proxy logs `Refused a dashboard request from origin http://localhost:8590; add
it to proxy.dashboard.allowedOrigins if expected`. Passing the browser's `Host` with
`proxy_set_header Host $http_host` (`$host` drops the port), or listing the address in
`proxy.dashboard.allowedOrigins`, puts the page live.

The same entrance passes the browser's address too, with `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for`,
which the dashboard reads only from nginx: the demo gives nginx a fixed address, `10.85.90.10`, and lists it in
`proxy.dashboard.trustedProxies`. A scrape from the Paths view shows in the proxy's Activity view from `10.85.90.1`, the
address a browser on this machine reaches the containers from, not from nginx's, so each user behind nginx has a
separate limit on wrong logins; see [Client Addresses](dashboard-exposure.md#client-addresses).

<figure markdown="span">
  ![The dashboard through nginx beside the one reached directly, both live](images/nginx-demo/dashboard-live.webp#only-dark){ loading=lazy }
  ![The dashboard through nginx beside the one reached directly, both live](images/nginx-demo/dashboard-live-light.webp#only-light){ loading=lazy }
  <figcaption>With the WebSocket's headers and the browser's Host passed on, the dashboard updates through nginx</figcaption>
</figure>

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh nginx-log [n]` | Shows the last n gRPC calls nginx passed to the proxy (default 12), by agent | Reads nginx's access log, a line per call as it ends, and names each agent by its address |
| `demo.sh nginx-stock` | The agents' entrance with nginx's default stream timeouts, 60 seconds | Copies `nginx/agents-stock.conf` in as `conf.d/agents.conf` and reloads nginx |
| `demo.sh nginx-long-timeouts` | Both stream timeouts raised to a day | `nginx/agents-long-timeouts.conf`: `client_body_timeout` and `grpc_read_timeout` of `1d` |
| `demo.sh nginx-short-timeouts` | Both stream timeouts cut to 20 seconds | `nginx/agents-short-timeouts.conf`: both at `20s` |
| `demo.sh nginx-workers` | Lists nginx's processes, the old workers a reload left among them | `ps` in the nginx container |
| `demo.sh nginx-shutdown-timeout` | nginx's old workers close their connections 10 seconds after a reload | Copies `nginx/main-shutdown-timeout.conf` (`worker_shutdown_timeout 10s`) into `main.d` and restarts nginx |
| `demo.sh keepalive <secs>` | The proxy's stream keepalive interval, for both directions | Stops nginx, recreates the proxy with `-Dproxy.internal.streamKeepAliveSecs=<secs>`, and starts nginx again, which looks up the new proxy's address |
| `demo.sh dashboard-stock` | The dashboard's entrance as a plain `proxy_pass` | `nginx/dashboard-stock.conf` in as `conf.d/dashboard.conf`, and a reload |
| `demo.sh dashboard-upgrade` | The same, passing the WebSocket handshake's headers | `nginx/dashboard-upgrade.conf`: HTTP/1.1, `Upgrade`, and `Connection` |
| `demo.sh dashboard-host` | The same, passing the browser's `Host` and address too | `nginx/dashboard-host.conf`: `proxy_set_header Host $http_host`, and `X-Forwarded-For`, which the proxy trusts from nginx |
| `demo.sh reset` | nginx and the proxy as `make up` starts them | nginx started if it had stopped, the stock configs, no `worker_shutdown_timeout`, a restart of nginx if anything differed, and the default keepalive |
| `make tour [PART=n]` | Walks through the guided tour, from part 1 or the one given, pausing before each step | First runs `reset`, so a part starts from the demo as `make up` starts it |
| `make status` | The containers, nginx's configs in use, its old workers, the proxy's keepalive, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the proxy's screens page, which holds the proxy's dashboard, directly and through nginx, agent-current's, and Prometheus, in the browser |  |

`reset` undoes every scenario. For a clean slate, `make down && make up`.

## Next Steps { #going-further }

- The demo's [README](https://github.com/pambrose/prometheus-proxy/tree/master/demos/nginx) has these scenarios as
  a guided tour, explaining how each one works, and lists the files that set the demo up, nginx's configs among them.
- [nginx Reverse Proxy](advanced.md#nginx-reverse-proxy) covers the settings this demo uses, for your own nginx.
- [Exposing the Proxy Dashboard](dashboard-exposure.md#behind-a-reverse-proxy) covers putting the dashboard behind a
  reverse proxy.
- The other demos, in the order the [Demos](demos/index.md) page gives them:
    - [Basics Demo](basics-demo.md): the whole system on one machine, the proxy and its dashboard, three agents behind
      a simulated firewall, Prometheus, and Grafana
    - [Network Demo](network-demo.md): a simulated WAN between the agents and the proxies, and what a far, thin, dead,
      flaky, or missing link does
    - [Kubernetes Demo](kubernetes-demo.md): the Helm charts on two kind clusters, with Kubernetes doing the operating
      and the target cluster exposing nothing
    - [Ktor Demo](ktor-demo.md): a coffee shop, a Ktor app that runs the agent in its JVM through the Ktor plugin
    - [Spring Boot Demo](spring-boot-demo.md): a roastery, a Spring Boot app in Java whose agent the starter starts
      from properties
    - [Plain Kotlin Demo](plain-kotlin-demo.md): a bakery's ovens, workers with no framework or HTTP server, each
      reading its metrics in-process
    - [Go Demo](go-demo.md): three food trucks, Go programs whose only way out is an HTTP proxy, each with the agent in
      a few lines of its `main`
    - [Rust Demo](rust-demo.md): three vending machines, Rust programs in other people's buildings, which prove who
      they are and move to a standby proxy by themselves

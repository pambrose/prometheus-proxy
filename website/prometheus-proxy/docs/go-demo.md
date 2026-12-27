---
icon: lucide/truck
---

# Go Demo

The repository ships a demo of the agent embedded in a [Go program](go-agent.md): three food trucks, each the same small
program with no HTTP server. As on many company networks, the only way out of theirs is an HTTP proxy, Squid. Each truck
runs the agent in-process. It connects out through Squid to a Prometheus proxy, and answers each scrape by calling the
truck's metrics handler.

It shows:

- the agent wired into a Go program, in a few lines of its `main`;
- a program that listens on no port, scraped through the proxy all the same;
- order times that reach Prometheus as [native histograms](configuration/agent.md#native-histograms);
- agents that get out [through an HTTP proxy](configuration/agent.md#going-out-through-an-http-proxy), and come back by
  themselves after it stops;
- a metrics handler that panics, then hangs, while the truck and its other metrics carry on.

The [Ktor](ktor-demo.md), [Spring Boot](spring-boot-demo.md), and [Plain Kotlin](plain-kotlin-demo.md) demos run the
agent in a JVM app.

``` mermaid
%%{init: {'flowchart': {'curve': 'linear'}}}%%
graph TB
  accTitle: The Go Demo's containers
  accDescr {
    Outside the firewall, on the proxy host, Grafana on port 3700 reads Prometheus on 9790, which reads the proxy's
    service discovery and scrapes each truck's paths through the proxy, dashboard 8794. Inside the firewall, three food
    trucks, each a Go program with no port, in a separate container, sit on a network with no way out but Squid, an HTTP
    proxy. Each truck's embedded agent calls its handlers in-process, and connects out to the proxy over gRPC with a
    token, through a tunnel it asks Squid for.
  }
  G[Grafana :3700] --> P[Prometheus :9790]
  P -->|reads /discovery, scrapes each truck's paths| Proxy[Proxy, agents on :443, dashboard :8794]
  %% Each truck's agent connects out, so its connection's arrowheads point to the proxy. The edges are written from the
  %% proxy, which keeps Squid and the agent below it, as two-way edges whose other arrowhead linkStyle takes off, as the
  %% Plain Kotlin Demo's is.
  Proxy <-->|a tunnel, which carries the agent's gRPC, outbound only| Squid[Squid, an HTTP proxy]
  Squid <-->|HTTPS_PROXY| Agent[embedded agent, in each of three trucks]
  Agent -->|calls the handlers in-process| Truck[truck: a Go program, no port, in a separate container]
  linkStyle 2 marker-end:none
  linkStyle 3 marker-end:none

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge.
  subgraph host ["<br>Outside Firewall<br>Proxy host"]
    G
    P
    Proxy
  end

  %% The trucks have no zone of their own inside the firewall's: Squid's edge would run through its title. The firewall
  %% class draws the firewall's zone's edge in the accent, and product the proxy's and the agent's boxes, as on the home
  %% page (javascripts/diagrams.js).
  subgraph inside ["<br>Inside Firewall"]
    Squid
    Agent
    Truck
  end
  class inside firewall
  class Proxy,Agent product
```

## Running It

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, GNU
`make`, and `curl`, as the [Demos](demos/index.md) page says.

`make up` runs the latest release's proxy image, from Docker Hub, and builds the truck from the checkout inside Docker,
so it needs no Go and no JDK. Until a release with everything the demo shows is on Docker Hub, it builds the proxy from
the checkout too, which needs a JDK 17 or later, as `make up-local` always does.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists
its targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/go
make up      # builds the truck, starts everything, prints the screens page's URL
make tour    # walks through the guided tour, pausing before each step
make down    # stops it and removes its containers and networks
```

The first `make up` pulls the images and builds the truck, which takes a few minutes. After that it starts in under a
minute.

Then open the proxy's [screens page](screens-page.md#screens), <http://localhost:8794/>, one browser tab that holds
every screen in the demo, each in a separate tab: the proxy's dashboard, Grafana, and Prometheus. `make open` opens it,
and the tour's links open in it.

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8794/> | `GO_DEMO_DASHBOARD_PORT` |
| Proxy dashboard | <http://localhost:8794/dashboard> | `GO_DEMO_DASHBOARD_PORT` |
| Grafana (no sign-in needed; admin / admin to edit) | <http://localhost:3700> | `GO_DEMO_GRAFANA_PORT` |
| Prometheus's targets | <http://localhost:9790/targets> | `GO_DEMO_PROMETHEUS_PORT` |
| The proxy's service discovery | <http://localhost:8780/discovery> | `GO_DEMO_PROXY_PORT` |

Each port is the [Basics Demo](basics-demo.md)'s plus 700, so the demos can run side by side. If a port is already
taken, set its variable from the table for `make up`, for example `GO_DEMO_GRAFANA_PORT=3701 make up`. `make up` saves
it in `docker/.env`, which every later command and docker compose read, so you set it once; delete its line there to go
back to the default.

Every port binds to `127.0.0.1` only, and the trucks and Squid publish none. The proxy's dashboard has no
authentication, and Grafana uses its default admin password, so this setup is for a laptop, not for anything shared.

## What's Running

| Service | Role |
|---|---|
| `taco-truck`, `pizza-truck`, `noodle-truck` | The food trucks: one Go program, run three times. Customers come at random, about two and a half a second at each truck, and order one of its two dishes. The agent runs in the program, and serves two paths: the orders and how long they took, and the fridge's temperature. |
| `squid` | The HTTP proxy, the trucks' only way out. It tunnels to port 443 alone, as Squid's usual rules do. |
| `proxy` | The stock proxy image, taking its agents on port 443, with a token the trucks' agents present and its service discovery on. Its agent port is reachable only on the compose network; its dashboard is on. |
| `prometheus` | One job that reads the proxy's service discovery and scrapes native histograms, and the proxy's own metrics. |
| `grafana` | Opens on the Food Trucks dashboard, which links to the proxy dashboard the project ships. |

## The Truck's Code

The truck's `main`, in
[`main.go`](https://github.com/pambrose/prometheus-proxy/blob/master/demos/go/app/main.go), opens the truck, gives the
agent its paths, and runs the two side by side:

```go
--8<-- "demos/go/app/main.go:main"
```

- **[`agent.ConfigFromEnv()`](go-agent.md#settings-from-the-environment)** reads the proxy and the token from
  `PROMETHEUS_PROXY` and `PROMETHEUS_AGENT_TOKEN`, which the demo's compose file sets.
- **[`Paths`](go-agent.md#serving-the-programs-metrics)** lists what the agent serves. Each path has an `http.Handler`,
  such as the Prometheus client's `promhttp.HandlerFor`, and labels, which the proxy's
  [service discovery](service-discovery.md) gives Prometheus. The truck's metrics and its fridge's are at separate
  paths, so one can fail without the other.
- **`agent.New()`** checks the settings, and connects to nothing. **`Run()`** connects, and answers scrapes until the
  context is done. When it can't connect, or a connection drops, it tries again every 3 seconds.
- **On a SIGTERM** the context is done: the truck serves the orders it has and takes no more, and the agent disconnects
  from the proxy, which drops its paths at once.
- **Nothing names Squid.** The agent's gRPC follows `HTTPS_PROXY`, which the compose file sets
  ([Through nginx, or an HTTP Proxy](go-agent.md#through-nginx-or-an-http-proxy)).

The truck's module takes the agent from the checkout, and a program of yours gets a release with `go get`
([Adding the Module](go-agent.md#adding-the-module)). On every merge, the project tests the truck against the
checkout (`make go-demo-check`), so a change to the agent's API that breaks it fails there.

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to where this page covers it.

| Part | What it shows | Why it matters |
|---|---|---|
| 1. [A truck with no port at all](#a-truck-with-no-port-at-all) | A Go program with no HTTP server and nothing listening is scraped anyway, through the agent its `main` starts | No port to open, secure, or route to |
| 2. [The trucks in Grafana](#the-trucks-in-grafana) | Three trucks' metrics, each found through the proxy's service discovery | A Go agent works with the proxy, its dashboard, and Prometheus as any agent does |
| 3. [Order times as native histograms](#order-times-as-native-histograms) | A histogram that's nine series as text reaches Prometheus as one, with finer buckets | Detail that no one had to choose buckets for, in fewer series |
| 4. [An HTTP proxy is the only way out](#an-http-proxy-is-the-only-way-out) | The agents get through Squid, and come back by themselves after it stops | The agent works on a network that lets nothing out directly |
| 5. [A broken sensor fails only its path](#a-broken-sensor-fails-only-its-path) | A handler panics, then hangs, and the truck and its other path carry on | Trouble with metrics never stops the program |

## Scenarios

The scenarios are the tour's parts, in order. `./demo.sh reset` puts back whatever they change.

### A Truck with No Port at All

`./demo.sh sockets` shows that compose publishes no port for the taco truck, and reads what the truck has open from
`/proc/net` on its network:

``` { .text .pp-output title="./demo.sh sockets" }
What the truck has open, from /proc/net on its network
  Listening:   nothing: no TCP port, and no UDP one
  Connected:   out to Squid, the HTTP proxy, on port 3128
```

The whole program, agent included, is one file of about 16 MB in an otherwise empty image, and runs in under 30 MB of
memory. Prometheus scrapes it all the same. Its agent registered two paths with the proxy, and Prometheus's one job for
the trucks reads the proxy's service discovery, so its config names no truck:

```yaml
--8<-- "demos/go/prometheus/prometheus.yml:discovery"
```

### The Trucks in Grafana

Grafana's Food Trucks dashboard shows the trucks and fridges scraped, the orders, how long they take, and each fridge's
temperature, and, below them, how the scrapes go.

The proxy's [dashboard](web-dashboard.md) lists the trucks' agents as it does any agent's, with the paths each serves
and their recent scrapes. They all come from one address, Squid's. A Go agent is smaller than the JVM's, and has no
dashboard, so the screens page has no tab for it, as it does for the other demos' agents
([What It Leaves Out](go-agent.md#what-it-leaves-out)).

### Order Times as Native Histograms

Each truck records how long its orders take in a histogram that has both forms: the classic one, with the six buckets
its code lists, and a native one, whose buckets the client makes as orders come, each at most 10% wider than the one
below. `./demo.sh histogram` reads the pizza truck's as text, as `curl` gets it, then as Prometheus stored it:

``` { .text .pp-output title="./demo.sh histogram" }
As text, which curl gets: http://localhost:8780/pizza_truck_metrics
  truck_order_seconds_bucket{le="0.25"} 6
  truck_order_seconds_bucket{le="0.5"} 652
  truck_order_seconds_bucket{le="1"} 1318
  truck_order_seconds_bucket{le="2"} 1326
  truck_order_seconds_bucket{le="4"} 1580
  truck_order_seconds_bucket{le="8"} 1860
  truck_order_seconds_bucket{le="+Inf"} 1862
  truck_order_seconds_sum 2936.6315977929944
  truck_order_seconds_count 1862
  9 series, for the buckets the truck's code lists

As Prometheus asks for it
  Content-Type: application/vnd.google.protobuf

What Prometheus stored for the pizza truck
  truck_order_seconds_bucket         0 series
  truck_order_seconds                1 series, with 40 buckets in use
```

Text can't carry the native form. Prometheus's job sets `scrape_native_histograms`, so it asks for protobuf, which can.
The proxy passes that on to the agent, and the agent to the truck's handler, so neither needs a setting for it. In
Grafana, the native buckets draw a heatmap whose two bands are the truck's two dishes, slices at about half a second and
whole pizzas at about four, which its p95 can't tell apart:

<figure markdown="span">
  ![Grafana's Food Trucks dashboard, with the pizza truck's order times as a heatmap of two bands](images/go-demo/order-times.webp#only-dark){ loading=lazy }
  ![Grafana's Food Trucks dashboard, with the pizza truck's order times as a heatmap of two bands](images/go-demo/order-times-light.webp#only-light){ loading=lazy }
  <figcaption>The Food Trucks dashboard: the heatmap's two bands are slices and whole pizzas</figcaption>
</figure>

### An HTTP Proxy Is the Only Way Out

`./demo.sh way-out` tries three ways from the taco truck's network to the proxy:

``` { .text .pp-output title="./demo.sh way-out" }
From the truck's network
  Straight to proxy:443                wget: bad address 'proxy:443'
  Through Squid, to proxy:443          HTTP/1.1 200 Connection established
  Through Squid, to proxy:50051        HTTP/1.1 403 Forbidden
```

The network has no route out, and the truck can't even look up the proxy's name. The agent asks Squid for a tunnel by
name, and Squid looks it up. Squid's usual rules tunnel only to port 443, so the demo's proxy takes its agents there,
with `proxy.agent.port`, rather than on 50051:

```bash
./demo.sh squid-stop
./demo.sh squid-start    # half a minute later
```

With Squid stopped, every agent's connection ends, the proxy drops the trucks' six paths, and the graphs in Grafana
stop. The trucks go on selling. Once Squid is back, each agent's next try gets through, within a few seconds, with
nothing restarted. The trucks' counters kept counting, so the orders from the outage are in the totals: only the scrapes
in between are missing.

### A Broken Sensor Fails Only Its Path

The agent runs in the truck's process, so it matters what it does when a handler goes wrong
([How It Treats the Program](go-agent.md#how-it-treats-the-program)). The fridge's handler reads a temperature sensor
for each scrape:

```go
--8<-- "demos/go/app/fridge.go:fridge"
```

Three scenarios break the taco truck's sensor, two ways, and fix it, each scraping both of the truck's paths:

- `./demo.sh fridge panic` unplugs the sensor, and the handler panics. In a Go program, a panic nobody recovers ends the
  whole program. The agent recovers this one, logs it with its stack, and answers the scrape with a 503.
- `./demo.sh fridge hang` makes the sensor stick, so a read of it never returns. At the scrape's timeout, here 2
  seconds, the agent answers with a 408 and leaves the call behind. Until that call returns, it answers the path's
  scrapes with a 503 at once, so stuck calls don't pile up:

    ``` { .text .pp-output title="./demo.sh fridge hang" }
    The taco truck's fridge sensor is stuck, and reading it never returns
    A scrape of each of its paths, twice:
      /taco_truck_fridge      408 in 2.1s
      /taco_truck_metrics     200 in 0.0s  truck_orders_total{dish="burrito"} 599
      /taco_truck_fridge      503 in 0.0s
      /taco_truck_metrics     200 in 0.0s  truck_orders_total{dish="burrito"} 599
    ```

- `./demo.sh fridge fix` fixes it, and the next scrape reads it as usual, with nothing restarted.

All the while the truck stays open, and its orders path answers as before. The screens page shows the one path failing
beside Grafana: <http://localhost:8794/screens#proxy/paths+grafana>

<figure markdown="span">
  ![The proxy dashboard's Paths view, with the taco truck's fridge path failing and its orders path up](images/go-demo/paths.webp#only-dark){ loading=lazy }
  ![The proxy dashboard's Paths view, with the taco truck's fridge path failing and its orders path up](images/go-demo/paths-light.webp#only-light){ loading=lazy }
  <figcaption>The proxy dashboard's Paths view: the taco truck's fridge path fails, and its orders path doesn't</figcaption>
</figure>

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh sockets` | Shows that the taco truck publishes no port and listens on none, what it uses, and the trucks' targets in Prometheus | `docker port` and `docker stats` of the truck, `/proc/net` read from a container on its network, since its image has no shell, and Prometheus's targets API |
| `demo.sh histogram` | Reads the pizza truck's order times as text, then as Prometheus stores them | `curl` of the proxy's `/pizza_truck_metrics`, as text and asking for protobuf, and queries to Prometheus |
| `demo.sh way-out` | Tries to reach the proxy from the taco truck's network directly, then through Squid to ports 443 and 50051 | `wget`, and HTTP `CONNECT` requests to Squid, from a container on the truck's network |
| `demo.sh squid-stop` | Stops Squid, the trucks' only way out | `docker compose stop squid` |
| `demo.sh squid-start` | Starts Squid again, and waits for the agents to reconnect | `docker compose start squid` |
| `demo.sh fridge <panic\|hang\|fix>` | Unplugs, sticks, or fixes the taco truck's fridge sensor, and scrapes both its paths | A signal to the truck, `SIGUSR1`, `SIGUSR2`, or `SIGHUP`, which its `watchForFaults` takes |
| `demo.sh reset` | Starts Squid and fixes the sensor, whatever the scenarios left |  |
| `make tour [PART=n]` | Walks through the guided tour, from part 1 or the one given, pausing before each step |  |
| `make status` | The containers, the trucks' paths, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the proxy's screens page, which holds its dashboard, Grafana, and Prometheus, in the browser |  |

## Next Steps { #going-further }

- The demo's [README](https://github.com/pambrose/prometheus-proxy/tree/master/demos/go) has its guided tour and lists
  the files that set it up. The truck's code is in `demos/go/app`.
- [Go Agent](go-agent.md) covers the module the trucks use: its settings, how it treats the program, and what the JVM
  agent has that it leaves out.
- Between real networks, an HTTP proxy could read the agent's token, so connect with [TLS](go-agent.md#tls). The demo's
  stays on compose networks, so it goes without.
- The other demos, in the order the [Demos](demos/index.md) page gives them:
    - [Basics Demo](basics-demo.md): the whole system on one machine, the proxy and its dashboard, three agents behind
      a simulated firewall, Prometheus, and Grafana
    - [Network Demo](network-demo.md): a simulated WAN between the agents and the proxies, and what a far, thin, dead,
      flaky, or missing link does
    - [nginx Demo](nginx-demo.md): nginx between the agents and the proxy, its stream timeouts, its reloads, and TLS
      ended on one port
    - [Kubernetes Demo](kubernetes-demo.md): the Helm charts on two kind clusters, with Kubernetes doing the operating
      and the target cluster exposing nothing
    - [Ktor Demo](ktor-demo.md): a coffee shop, a Ktor app that runs the agent in its JVM through the Ktor plugin
    - [Spring Boot Demo](spring-boot-demo.md): a roastery, a Spring Boot app in Java whose agent the starter starts
      from properties
    - [Plain Kotlin Demo](plain-kotlin-demo.md): a bakery's ovens, workers with no framework or HTTP server, each
      reading its metrics in-process
    - [Rust Demo](rust-demo.md): three vending machines, Rust programs in other people's buildings, which prove who
      they are and move to a standby proxy by themselves

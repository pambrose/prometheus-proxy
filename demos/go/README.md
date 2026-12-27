# Go Demo

A self-contained demo of Prometheus Proxy's agent embedded in a Go program. Three food trucks, selling tacos, pizza,
and noodles, each run the same small program, with no HTTP server. As on many company networks, the only way out of
theirs is an HTTP proxy, Squid. Each truck runs the agent in-process: it connects out through Squid to a
Prometheus proxy, and answers each scrape by calling the truck's metrics handler.

The demo shows a truck listening on no port, its metrics in Grafana all the same, order times that reach Prometheus as
native histograms, agents that get through an HTTP proxy and come back after it goes down, and a handler that panics or
hangs without taking the truck, or its other metrics, with it.

The website's [Go Demo](https://prometheus-proxy.com/go-demo/) page walks through it, and
[Go Agent](https://prometheus-proxy.com/go-agent/) covers the module the trucks use. The agent in a JVM app is in the
[Ktor demo](../ktor), the [Spring Boot demo](../spring-boot), and the [plain Kotlin demo](../plain-kotlin).

```mermaid
flowchart TB
  subgraph road["The road: a network with no way out but Squid"]
    agent["embedded agent<br/>in each of the three trucks"]
    main["truck: a Go program<br/>no HTTP server, no port"]
    squid["Squid, an HTTP proxy<br/>tunnels to port 443 alone"]
  end

  subgraph office["The proxy host"]
    proxy["proxy, agents on 443<br/>scrapes :8780<br/>dashboard :8794"]
    prometheus["Prometheus :9790<br/>native histograms on"]
    grafana["Grafana :3700<br/>Food Trucks dashboard"]
  end

  agent -->|"calls its handlers<br/>in-process"| main
  agent ==>|"HTTPS_PROXY"| squid
  squid ==>|"a tunnel, which carries<br/>the agent's gRPC<br/>outbound only"| proxy
  prometheus -->|"reads /discovery<br/>scrapes the trucks' paths"| proxy
  grafana -->|queries| prometheus

  style road stroke:#c0392b,stroke-width:2px,stroke-dasharray:6 4
```

## Quick Start

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, GNU
`make`, and `curl`. Where GNU make is installed as `gmake`, type `gmake` wherever these instructions say `make`.

`make up` runs the latest release's proxy image, from Docker Hub, and builds the truck from the checkout inside Docker,
so it needs no Go and no JDK. Until a release with everything the demo shows is on Docker Hub, it builds the proxy from
the checkout too, which needs a JDK 17 or later, as `make up-local` always does.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists
its targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/go
make up      # builds the truck, starts everything, and prints the screens page's URL
make tour    # walks through the guided tour below, pausing before each step
make down    # stops it and removes its containers and networks
```

The first `make up` pulls the images and builds the truck, which takes a few minutes. After that it starts in under a
minute.

Then open the proxy's [screens page](https://prometheus-proxy.com/screens-page/), one browser tab that holds every
screen in the demo, each in a separate tab: the proxy's dashboard, Grafana, and Prometheus. `make open` opens it, and
the guided tour's links open in it: <http://localhost:8794/>

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8794/> | `GO_DEMO_DASHBOARD_PORT` |
| Proxy dashboard | <http://localhost:8794/dashboard> | `GO_DEMO_DASHBOARD_PORT` |
| Grafana (no sign-in needed; admin / admin to edit) | <http://localhost:3700> | `GO_DEMO_GRAFANA_PORT` |
| Prometheus's targets | <http://localhost:9790/targets> | `GO_DEMO_PROMETHEUS_PORT` |
| The proxy's service discovery | <http://localhost:8780/discovery> | `GO_DEMO_PROXY_PORT` |

Each port is the basics demo's plus 700, so the demos can run side by side. If a port is already taken, set its variable
from the table for `make up`, for example `GO_DEMO_GRAFANA_PORT=3701 make up`. `make up` saves it in `docker/.env`, which
every later command and docker compose read, so you set it once; delete its line there to go back to the default.

Every port binds to `127.0.0.1` only, and the trucks and Squid publish none. The proxy's dashboard has no
authentication, and Grafana uses its default admin password, so this setup is for a laptop, not for anything shared.

## What's Running

| Service | Role |
|---|---|
| `taco-truck`, `pizza-truck`, `noodle-truck` | The food trucks (`app/`): one Go program, run three times, with `TRUCK` naming each one. Customers come at random, about two and a half a second at each truck, and order one of its two dishes. The agent runs in the program, and serves two paths: `/<truck>_truck_metrics`, the orders and how long they took, and `/<truck>_truck_fridge`, the fridge's temperature. |
| `squid` | The HTTP proxy, the trucks' only way out. It tunnels to port 443 alone, as Squid's usual rules do. Not published on the host. |
| `proxy` | The stock proxy image, taking its agents on port 443, with a token the trucks' agents present and its service discovery on. Its agent port is reachable only on the compose network; its dashboard is on. |
| `prometheus` | One job that reads the proxy's service discovery and scrapes native histograms, with the fridges relabeled as a separate job, and the proxy's own metrics. |
| `grafana` | Opens on the **Food Trucks** dashboard. The project's **Prometheus Proxy** dashboard (`grafana/prometheus-proxy.json`) is linked from its top bar. |

The trucks and Squid are on an internal network, `road`, with no route out. Squid is also on the network the proxy,
Prometheus, and Grafana are on, `office`.

The agent's token, `demo-food-truck-token`, is in `docker/compose.yml`, a public file, so this suits a laptop and
nothing else; never reuse it.

## The Truck's Code

The truck's `main` (`app/main.go`) opens the truck, gives the agent its paths, and runs the two side by side:

```go
	// The proxy and the token, from the environment
	config, err := agent.ConfigFromEnv()
	if err != nil {
		fail("The agent's settings can't be used", err)
	}
	labels := map[string]string{"truck": name}
	config.Name = name + "-truck"
	config.Paths = []agent.Path{
		{Path: name + "_truck_metrics", Handler: truck.metrics, Labels: labels},
		{Path: name + "_truck_fridge", Handler: fridge, Labels: labels},
	}
	a, err := agent.New(config)
	if err != nil {
		fail("The agent can't start", err)
	}

	// The agent runs beside the truck, and stops when it does
	var running sync.WaitGroup
	running.Go(func() { _ = a.Run(ctx) })

	truck.sell(ctx)
	running.Wait()
```

- `agent.ConfigFromEnv()` reads the proxy and the token from `PROMETHEUS_PROXY` and `PROMETHEUS_AGENT_TOKEN`, which
  `docker/compose.yml` sets.
- `Paths` lists what the agent serves. Each path has an `http.Handler`, such as the Prometheus client's
  `promhttp.HandlerFor(registry, …)`, and labels, which the proxy's service discovery gives Prometheus.
- `agent.New()` checks the settings, and connects to nothing. `Run()` connects, and answers scrapes until the context is
  done. When it can't connect, or a connection drops, it tries again every 3 seconds.
- On a SIGTERM the context is done: the truck serves the orders it has and takes no more, and the agent disconnects from
  the proxy, which drops its paths at once.
- Nothing here names Squid. The agent's gRPC follows `HTTPS_PROXY`, which `docker/compose.yml` sets.

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to its section under [Guided
Tour](#guided-tour).

| Part | What it shows | Why it matters |
|---|---|---|
| 1. [A truck with no port at all](#1-a-truck-with-no-port-at-all) | A Go program with no HTTP server and nothing listening is scraped anyway, through the agent its `main` starts | No port to open, secure, or route to |
| 2. [The trucks in Grafana](#2-the-trucks-in-grafana) | Three trucks' metrics, each found through the proxy's service discovery | A Go agent works with the proxy, its dashboard, and Prometheus as any agent does |
| 3. [Order times as native histograms](#3-order-times-as-native-histograms) | A histogram that's nine series as text reaches Prometheus as one, with finer buckets | Detail that no one had to choose buckets for, in fewer series |
| 4. [An HTTP proxy is the only way out](#4-an-http-proxy-is-the-only-way-out) | The agents get through Squid, and come back by themselves after it stops | The agent works on a network that lets nothing out directly |
| 5. [A broken sensor fails only its path](#5-a-broken-sensor-fails-only-its-path) | A handler panics, then hangs, and the truck and its other path carry on | Trouble with metrics never stops the program |

## Guided Tour

`make tour` walks through these parts one step at a time, about 12 minutes in all. To follow them here instead, run the
scenario commands from `demos/go`; each prints what to watch. Leave about a minute between parts so the graphs catch up.

1. A truck with no port at all (2 min)
2. The trucks in Grafana (2 min)
3. Order times as native histograms (2 min)
4. An HTTP proxy is the only way out (3 min)
5. A broken sensor fails only its path (3 min)

### 1. A Truck with No Port at All

A Go program usually serves its metrics on a port, which Prometheus has to be able to reach. Here the agent in each
truck connects out to the proxy instead, so the truck has no HTTP server at all.

```bash
./demo.sh sockets
```

Compose publishes no port for the taco truck, and the truck listens on nothing: its only connection is the one its agent
opened, to Squid. The whole program, agent included, is one file of about 16 MB in an otherwise empty image, and runs in
under 30 MB of memory. Prometheus scrapes the truck's two paths through the proxy all the same. Its config names no
truck: its one job for them, `truck`, reads the proxy's service discovery, which lists each path an agent registered.
Prometheus's targets page lists all six: <http://localhost:8794/screens#prometheus/targets>

### 2. The Trucks in Grafana

Grafana lands on the **Food Trucks** dashboard: trucks and fridges scraped, agents connected, orders a minute, and how
long an order takes, then each truck's orders, order times, and fridge temperature, and how the scrapes go. Open it in
the screens page: <http://localhost:8794/screens#grafana>

The proxy dashboard's Agents view lists the three trucks' agents as it does any agent's, with the paths each serves and
their recent scrapes. They all come from one address, Squid's: <http://localhost:8794/screens#proxy>

A Go agent is smaller than the JVM's, and has no dashboard, so the screens page has no tab for it, as it does for the
other demos' agents. [What It Leaves Out](https://prometheus-proxy.com/go-agent/#what-it-leaves-out) compares the two.

### 3. Order Times as Native Histograms

Each truck records how long its orders take in a histogram that has both forms: the classic one, with the six buckets
its code lists, and a [native one](https://prometheus-proxy.com/configuration/agent/#native-histograms), whose buckets
the client makes as orders come.

```bash
./demo.sh histogram
```

It reads the pizza truck's order times as text, as `curl` gets them, which holds only the classic form: nine series,
`_bucket`, `_sum`, and `_count`. Prometheus's job sets `scrape_native_histograms`, so it asks for protobuf, which holds
the native form too, and it stores the histogram as one series and no `_bucket`. The proxy passes on what Prometheus
asks for, and the agent passes it to the truck's handler, so the trucks need no setting for it.

In Grafana, **Order times at the pizza truck** draws the native buckets as a heatmap. Its two bands are the two dishes,
slices at about half a second and whole pizzas at about four, which **Order time p95, by truck** can't tell apart:
<http://localhost:8794/screens#grafana>

### 4. An HTTP Proxy Is the Only Way Out

```bash
./demo.sh way-out
```

It tries three ways from the taco truck's network to the proxy. Straight to `proxy:443` fails, since the network has no
route out, and the truck can't even look up the name. Through Squid to `proxy:443` works: the agent asks Squid for a
tunnel by name, and Squid looks it up. Through Squid to `proxy:50051`, the proxy's usual agent port, is forbidden, since
Squid's usual rules tunnel only to 443, so the demo's proxy takes its agents there (`proxy.agent.port`).
[Going Out through an HTTP Proxy](https://prometheus-proxy.com/configuration/agent/#going-out-through-an-http-proxy)
covers the logins and exceptions.

```bash
./demo.sh squid-stop
./demo.sh squid-start    # half a minute later
```

With Squid stopped, every agent's connection ends, the proxy drops the trucks' six paths, and the graphs in Grafana
stop. The trucks go on selling. Once Squid is back, each agent's next try gets through, within a few seconds, with
nothing restarted. The trucks' counters kept counting, so the orders from the outage are in the totals: only the scrapes
in between are missing. Watch the paths go and come back beside Grafana:
<http://localhost:8794/screens#proxy/paths+grafana>

### 5. A Broken Sensor Fails Only Its Path

The agent runs in the truck's process, so it matters what it does when a handler goes wrong. The fridge's handler reads
a temperature sensor for each scrape, and the taco truck's can be broken two ways:

```bash
./demo.sh fridge panic
./demo.sh fridge hang
./demo.sh fridge fix
```

- **Unplugged, the sensor makes the handler panic.** In a Go program, a panic nobody recovers ends the whole program.
  The agent recovers this one, logs it with its stack, and answers the scrape with a 503.
- **Stuck, it never returns.** At the scrape's timeout, the agent answers with a 408 and leaves the call behind. Until
  that call returns, it answers the path's scrapes with a 503 at once, so stuck calls don't pile up.
- **Fixed, it's read as usual,** with nothing restarted.

All the while the truck stays open, and its orders path answers as before. The proxy dashboard's Paths view shows the
one path failing, and Grafana's **Scrape up, by path** the same: <http://localhost:8794/screens#proxy/paths+grafana>

That's the tour. The other demos, in the order the docs site's [Demos](https://prometheus-proxy.com/demos/) page gives
them:

- [Basics demo](../basics): the whole system on one machine, the proxy and its dashboard, three agents behind a
  simulated firewall, Prometheus, and Grafana
- [Network demo](../network): a simulated WAN between the agents and the proxies, and what a far, thin, dead, flaky, or
  missing link does
- [nginx demo](../nginx): nginx between the agents and the proxy, its stream timeouts, its reloads, and TLS ended on one
  port
- [Kubernetes demo](../kubernetes): the Helm charts on two kind clusters, with Kubernetes doing the operating and the
  target cluster exposing nothing
- [Ktor demo](../ktor): a coffee shop, a Ktor app that runs the agent in its JVM through the Ktor plugin
- [Spring Boot demo](../spring-boot): a roastery, a Spring Boot app in Java whose agent the starter starts from
  properties
- [Plain Kotlin demo](../plain-kotlin): a bakery's ovens, workers with no framework or HTTP server, each reading its
  metrics in-process
- [Rust demo](../rust): three vending machines, Rust programs in other people's buildings, which prove who they are and
  move to a standby proxy by themselves

The demos use different ports, so they can run side by side, but each takes memory and CPU: `make down` stops this one
and frees its resources.

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh sockets` | Shows that the taco truck publishes no port and listens on none, what it uses, and the trucks' targets in Prometheus | `docker port` and `docker stats` of the truck, `/proc/net` read from a container on its network, since its image has no shell, and Prometheus's targets API |
| `demo.sh histogram` | Reads the pizza truck's order times as text, then as Prometheus stores them | `curl` of the proxy's `/pizza_truck_metrics`, as text and asking for protobuf, and queries to Prometheus |
| `demo.sh way-out` | Tries to reach the proxy from the taco truck's network directly, then through Squid to ports 443 and 50051 | `wget`, and HTTP `CONNECT` requests to Squid, from a container on the truck's network |
| `demo.sh squid-stop` / `squid-start` | Stops Squid, the trucks' only way out, and starts it again, waiting for the agents to reconnect | `docker compose stop squid` and `start squid` |
| `demo.sh fridge <panic\|hang\|fix>` | Unplugs, sticks, or fixes the taco truck's fridge sensor, and scrapes both its paths | A signal to the truck, `SIGUSR1`, `SIGUSR2`, or `SIGHUP`, which `watchForFaults` in `app/main.go` takes |
| `demo.sh reset` | Starts Squid and fixes the sensor, whatever the scenarios left |  |
| `make tour [PART=n]` | Walks through the guided tour above, from part 1 or the one given, pausing before each step |  |
| `make status` | The containers, the trucks' paths, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the proxy's screens page, which holds its dashboard, Grafana, and Prometheus, in the browser |  |

## How It's Put Together

| File | What it sets up |
|---|---|
| `app/` | The truck: a Go module of its own, whose `go.mod` takes the agent from this checkout's `go/`. `main.go` is its `main`, with the agent, `truck.go` the truck, its menus, and its metrics, and `fridge.go` the fridge, its handler, and its sensor's faults. |
| `app/Dockerfile` | Builds the truck inside Docker, with the checkout's `go/` as a second build context, into an image that holds only the program |
| `docker/compose.yml` | The services, their two networks, their ports, their images, and the trucks' settings |
| `config/proxy.conf` | The proxy's agent port, dashboard, screens page's screens, metrics, and service discovery; its token comes from the environment |
| `squid/squid.conf` | Squid's rules: tunnels, to port 443 alone |
| `prometheus/prometheus.yml` | One job from the proxy's service discovery, with native histograms on and the fridges as a separate job, and the proxy's own metrics |
| `grafana/` | The provisioned datasource, dashboard folder, and Food Trucks dashboard |
| `Makefile` | The demo's targets: `make up`, `make up-local`, `down`, `status`, `open`, `tour`, and `logs`, which `make help` lists, and `screenshots`, which it leaves out, since it's for maintaining the site |
| `demo.sh` | Starting, stopping, and the scenarios. Its `NEEDS_RELEASE_AFTER` is the newest release that lacks something the demo shows: until the release the docs give is later and its image is on Docker Hub, `make up` builds the proxy from this checkout, as `make up-local` does, so set it to the latest release on Docker Hub when the demo comes to use something no release has yet |
| `bin/screenshots.sh` | The Go Demo page's screenshots of the proxy's screens page, in the dark and light themes. `make screenshots` builds and starts the demo, waits five minutes so Grafana's graphs have some history, takes the heatmap, unplugs the taco truck's sensor for the second shot, and fixes it, and writes the shots to `website/prometheus-proxy/docs/images/go-demo/` (needs Chrome, ImageMagick 7, and `cwebp`). While checking a change, `SKIP_HISTORY_WAIT=1` skips the wait, and `WAIT_SECS` sets how long each wait for the scene may take before the script fails (default 150) |

From the repository root, `make check-rules` validates the Prometheus config with promtool, `ConfigFileKeysTest` checks
every key in `config/proxy.conf` against `config/config.conf`, and `make go-demo-check`, which CI runs, vets the truck
and runs its tests against this checkout's agent, so a change to the agent's API that breaks it fails the build.

## Troubleshooting

- **`port is already allocated`**: another service holds the port. Move it with the variables above.
- **The first `make up` is slow**: it downloads the truck's Go modules to build it; Docker keeps them, so the next build
  takes seconds.
- **A truck logs `The agent isn't connected to its proxy` as the demo starts**: the trucks start in a moment, and the
  proxy takes a few seconds, so an agent's first try can fail. The next one, 3 seconds later, gets through.
- **No truck in Prometheus's targets**: Prometheus reads the proxy's service discovery every 5 seconds. Give it ten
  seconds, check that Squid is running with `make status`, or read `make logs SERVICE=taco-truck`.
- **A scenario left things in an odd state**: `./demo.sh reset` starts Squid and fixes the sensor. For a clean slate,
  `make down && make up`.
- The proxy logs a warning at startup that its dashboard has no authentication. That's expected here, and is why every
  port binds to `127.0.0.1`.
- Each truck logs a warning at startup that its agent has a token but not TLS. That's expected here too: its traffic
  stays on the compose networks. An HTTP proxy between real networks could read the token, so use
  [TLS](https://prometheus-proxy.com/go-agent/#tls) there. The [Ktor demo](../ktor) runs an agent over TLS.

---
icon: lucide/cup-soda
---

# Rust Demo

The repository ships a demo of the agent embedded in a [Rust program](rust-agent.md): three vending machines, at a gym,
an office, and a station, each the same small program with no HTTP server. Their operator can't open those buildings'
firewalls, and the machines are in strangers' hands. Each runs the agent in-process. It connects out to the operator's
Prometheus proxy over mutual TLS, with a token for its site, and moves to a standby proxy when the first goes down.

It shows:

- the agent wired into a Rust program that has no async code, on a thread of its own;
- a program that listens on no port, scraped through the proxy all the same;
- [mutual TLS](security/tls.md#tls-with-mutual-authentication), which refuses an agent with no certificate;
- a [token for each site](security/index.md#per-agent-identities-and-path-authorization), which keeps a stolen machine
  from posing as another;
- [failover](configuration/agent.md#proxy-failover) to a standby proxy, and the way back.

The [Go Demo](go-demo.md) embeds the agent in a Go program, and the [Ktor](ktor-demo.md),
[Spring Boot](spring-boot-demo.md), and [Plain Kotlin](plain-kotlin-demo.md) demos run it in a JVM app.

``` mermaid
%%{init: {'flowchart': {'curve': 'linear'}}}%%
graph TB
  accTitle: The Rust Demo's containers
  accDescr {
    Outside the firewall, on the operator's network, Grafana on port 3800 reads Prometheus on 9890, which reads the
    service discovery of two proxies, the primary, dashboard 8894, and the standby, dashboard 8895, and scrapes each
    machine's path through the proxy it's connected to. Inside the firewalls, three vending machines, each a Rust
    program with no port, in a separate container, have an embedded agent that reads the machine's metrics in-process.
    It connects out to the primary over gRPC with mutual TLS and a token for its site, and to the standby when the
    primary is down.
  }
  G[Grafana :3800] --> P[Prometheus :9890]
  P -->|reads /discovery, scrapes the machines' paths| Primary[Primary proxy, dashboard :8894]
  P --> Standby[Standby proxy, dashboard :8895]
  %% Each machine's agent connects out, so its connections' arrowheads point to the proxies. The edges are written from
  %% the proxies, which keeps the agent below them, as two-way edges whose other arrowhead linkStyle takes off, as the
  %% Go Demo's are.
  Primary <-->|gRPC over mutual TLS, outbound only| Agent[embedded agent, in each of three machines]
  Standby <-.->|when the primary is down| Agent
  Agent -->|reads the metrics in-process| Machine[vending machine: a Rust program, no port, in a separate container]
  linkStyle 3 marker-end:none
  linkStyle 4 marker-end:none

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge.
  subgraph host ["<br>Outside Firewall<br>The operator"]
    G
    P
    Primary
    Standby
  end

  %% The firewall class draws the firewall's zone's edge in the accent, and product the proxies' and the agent's boxes,
  %% as on the home page (javascripts/diagrams.js).
  %% The spaces after the inner zone's title widen the zone and set the title to the left of the agent's two edges, which
  %% would otherwise run through it. They're non-breaking, since others are dropped at a title's end.
  subgraph inside ["<br>&nbsp;&nbsp;Inside Firewall&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;"]
    Agent
    Machine
  end
  class inside firewall
  class Primary,Standby,Agent product
```

## Running It

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, GNU
`make`, and `curl`, as the [Demos](demos/index.md) page says.

`make up` runs the latest release's proxy image, from Docker Hub, and builds the machine from the checkout inside
Docker, so it needs no Rust and no JDK. `make up-local` builds the proxy from the checkout too, which needs a JDK 17 or
later.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists
its targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/rust
make up      # builds the machine, starts everything, prints the screens page's URL
make tour    # walks through the guided tour, pausing before each step
make down    # stops it and removes its containers and networks
```

The first `make up` pulls the images and builds the machine, which takes a few minutes. After that it starts in under a
minute.

Then open the [screens page](screens-page.md#screens), <http://localhost:8895/>, one browser tab that holds every
screen in the demo, each in a separate tab: both proxies' dashboards, Grafana, and Prometheus. The standby serves it,
since the tour stops the primary. `make open` opens it, and the tour's links open in it.

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8895/> | `RUST_DEMO_STANDBY_DASHBOARD_PORT` |
| The primary's dashboard | <http://localhost:8894/dashboard> | `RUST_DEMO_DASHBOARD_PORT` |
| The standby's dashboard | <http://localhost:8895/dashboard> | `RUST_DEMO_STANDBY_DASHBOARD_PORT` |
| Grafana (no sign-in needed; admin / admin to edit) | <http://localhost:3800> | `RUST_DEMO_GRAFANA_PORT` |
| Prometheus's targets | <http://localhost:9890/targets> | `RUST_DEMO_PROMETHEUS_PORT` |
| The primary's service discovery | <http://localhost:8880/discovery> | `RUST_DEMO_PROXY_PORT` |
| The standby's service discovery | <http://localhost:8881/discovery> | `RUST_DEMO_STANDBY_PORT` |

Each port is the [Basics Demo](basics-demo.md)'s plus 800, so the demos can run side by side. If a port is already
taken, set its variable from the table for `make up`, for example `RUST_DEMO_GRAFANA_PORT=3801 make up`. `make up` saves
it in `docker/.env`, which every later command and docker compose read, so you set it once; delete its line there to go
back to the default.

Every port binds to `127.0.0.1` only, and the machines publish none. The proxies' dashboards have no authentication, and
Grafana uses its default admin password, so this setup is for a laptop, not for anything shared.

## What's Running

| Service | Role |
|---|---|
| `gym-machine`, `office-machine`, `station-machine` | The vending machines: one Rust program, run three times. A customer comes every second or two and buys one of the site's two products, and a product that sells out is refilled. The agent runs in the program, and serves one path: the sales, the stock, and the cabinet's temperature. |
| `proxy` | The primary proxy, the stock image. It asks every agent for a certificate and a token, and has its service discovery on. Its agent port isn't published on the host; its dashboard is on. |
| `proxy-standby` | The same image, with a config that includes the primary's, so it takes the same machines. It serves the screens page. |
| `prometheus` | One job that reads both proxies' service discovery, and the proxies' own metrics. |
| `grafana` | Opens on the Vending Machines dashboard, which links to the proxy dashboard the project ships. |

## The Machine's Code

The machine's `main`, in
[`main.rs`](https://github.com/pambrose/prometheus-proxy/blob/master/demos/rust/app/src/main.rs), makes the machine,
gives the agent its path, and runs the two side by side:

```rust
--8<-- "demos/rust/app/src/main.rs:main"
```

- **[`Agent::from_env()`](rust-agent.md#settings-from-the-environment)** reads both proxies, the primary first, the
  site's token, and the CA to trust from the `PROMETHEUS_PROXY` and `PROMETHEUS_AGENT_TOKEN` variables and those for the
  proxy's certificate, which the demo's compose file sets.
- **[`client_certificate()`](rust-agent.md#tls)** adds the certificate the machine proves itself with, and its key.
- **[`Path::registry()`](rust-agent.md#serving-the-programs-metrics)** serves the machine's `prometheus-client`
  registry. Its label, `site`, goes to Prometheus through the proxy's [service discovery](service-discovery.md).
- **`build()`** checks the settings, and connects to nothing. When they can't work, as with no proxy set, this machine
  says so and doesn't open. [Running without a Proxy](rust-agent.md#running-without-a-proxy) shows a program that goes
  on without its agent.
- **[The agent has a thread to itself](rust-agent.md#without-tokio)**, with a tokio runtime on it, so nothing else in
  the program is async. When it can't connect, or a connection drops, it tries again every 3 seconds, and the machine
  sells on.
- **On a SIGTERM** the machine finishes its sale. Dropping `stop` then has the agent leave the proxy, which drops its
  path at once.

The machine's crate takes the agent from the checkout, and a program of yours gets a release from crates.io
([Adding the Crate](rust-agent.md#adding-the-crate)). On every merge, the project tests the machine against the
checkout (`make rust-demo-check`), so a change to the agent's API that breaks it fails there.

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to where this page covers it.

| Part | What it shows | Why it matters |
|---|---|---|
| 1. [A machine with no port](#a-machine-with-no-port) | A Rust program with no HTTP server and nothing listening is scraped anyway, through the agent its `main` starts | No port to open, secure, or route to |
| 2. [The machines in Grafana](#the-machines-in-grafana) | Three machines' metrics, each found through the proxies' service discovery | A Rust agent works with the proxy, its dashboard, and Prometheus as any agent does |
| 3. [A stolen machine](#a-stolen-machine) | With the gym's token alone, a thief can't connect. With the gym's certificate too, it connects, and can't have the office's path | One lost machine can't feed you another's numbers |
| 4. [The proxy goes down](#the-proxy-goes-down) | The machines move to the standby by themselves and keep selling, and go back when their connections to it end | A proxy can stop with nobody visiting a machine |

## Scenarios

The scenarios are the tour's parts, in order. `./demo.sh reset` puts back whatever they change.

### A Machine with No Port

`./demo.sh sockets` shows that compose publishes no port for the gym's machine, and reads what the machine has open from
`/proc/net` on its network:

``` { .text .pp-output title="./demo.sh sockets" }
What the machine has open, from /proc/net on its network
  Listening:   nothing: no TCP port, and no UDP one
  Connected:   out to the proxy, on port 50051
```

The whole program, agent included, is one file of about 6 MB in an otherwise empty image, and runs in a few MB of
memory. Prometheus scrapes it all the same. Its agent registered a path with the proxy, and Prometheus's one job for the
machines reads both proxies' service discovery, so its config names no machine:

```yaml
--8<-- "demos/rust/prometheus/prometheus.yml:discovery"
```

!!! note "For machines you alert on, list the targets"

    Service discovery suits this demo, which has no alerts. A machine that can reach neither proxy is in neither's list,
    so Prometheus drops its target rather than show it as down, and no alert on it fires.
    [Scraping an HA Pair](production.md#scraping-an-ha-pair) gives the job to use instead.

### The Machines in Grafana

Grafana's Vending Machines dashboard shows each site's sales, the stock left of each product, which falls until it sells
out and the machine refills it, and each cabinet's temperature. Below them is how the scrapes go, and which proxy each
machine is connected to.

<figure markdown="span">
  ![Grafana's Vending Machines dashboard in the screens page, with three machines' sales, stock, and temperatures](images/rust-demo/machines.webp#only-dark){ loading=lazy }
  ![Grafana's Vending Machines dashboard in the screens page, with three machines' sales, stock, and temperatures](images/rust-demo/machines-light.webp#only-light){ loading=lazy }
  <figcaption>The Vending Machines dashboard, in the screens page: every machine is scraped, and none listens on a port</figcaption>
</figure>

The primary's [dashboard](web-dashboard.md) lists the machines' agents as it does any agent's, with the identity each
one's token names, the path it serves, and the path's recent scrapes. A Rust agent is smaller than the JVM's, and has no
dashboard, so the screens page has no tab for it, as it does for the other demos' agents
([What It Leaves Out](rust-agent.md#what-it-leaves-out)).

### A Stolen Machine

Anyone can walk off with a vending machine, and with the credentials in it. Two scenarios have a thief take the gym's,
and claim to be the office's machine, to feed the operator false sales. Each prints what the thief and the proxy logged,
then removes the thief:

- `./demo.sh thief no-cert` brings the gym's token, and no certificate. The proxies ask each agent for one, and end the
  TLS handshake with an agent that has none, before anything else is read, the token included.
- `./demo.sh thief office` brings the gym's certificate too. The proxy takes the connection. The token then names the
  agent as `gym`, whose paths are `gym_*`, so the proxy refuses it the office's path:

    ``` { .text .pp-output title="The thief's log" }
    WARN prometheus_proxy_agent::paths: The proxy refused a path path="office_machine_metrics" cause="NOT_AUTHORIZED" reason="Agent identity 'gym' is not authorized to register path /office_machine_metrics" retried=false proxy="proxy:50051"
    ```

With nothing left to serve, a refused agent ends its connection, and tries again every 3 seconds. The office's machine
is scraped all the while. Both checks are in the proxies' config:

``` { .hocon title="demos/rust/config/proxy.conf" }
--8<-- "demos/rust/config/proxy.conf:security"
```

!!! warning "What these checks don't do"

    - **The token decides which paths an agent can have, not the certificate.** The proxy takes any certificate its CA
      signed, whichever machine it was made for. With one token for every site, any machine could pose as any other.
    - **The gym's thief can still take the gym's path.** To stop it, remove the gym's identity from both proxies'
      config, or change its token, and restart them.
    - **The demo's credentials are public.** Its certificates are the repository's
      [test ones](security/tls.md#using-the-included-test-certificates), one pair for every machine, and its tokens are
      in a public file. Give each real machine its own certificate
      ([Creating Certificates](security/tls.md#creating-certificates)) and its own token
      ([Per-Agent Identities](security/index.md#per-agent-identities-and-path-authorization)).

### The Proxy Goes Down

Nobody can reconfigure a machine in a locked building when a proxy fails, so each has the standby's address from the
start: `PROMETHEUS_PROXY` is `proxy:50051,proxy-standby:50051`.

```bash
./demo.sh proxy-stop
./demo.sh proxy-start
./demo.sh standby-restart
```

- **`proxy-stop`** stops the primary, which ends the agents' connections. Each tries the primary again, can't connect,
  and moves on to the standby, all within a few seconds. The machines go on selling, and their counters keep counting:

    ``` { .text .pp-output title="./demo.sh proxy-stop" }
    The primary proxy is stopped, and the machines were on the standby within 4s
      The primary:   0 of the 3 machines
      The standby:   3 of the 3 machines
      Items the gym's machine sold before:  33
      Items it has sold now:                35
    ```

- **`proxy-start`** starts the primary again, and the machines stay on the standby. An agent changes proxies only when
  its connection ends.
- **`standby-restart`** ends those connections. Each agent starts again from the head of its list, and the primary
  answers. With two proxies of your own, restart the standby at a quiet time once the primary is back.

Prometheus follows by itself, since its job reads both proxies' service discovery. While the primary is stopped,
Prometheus keeps the targets it last listed, which are down, beside the standby's, which are up, so the dashboard takes
the larger of a machine's two (`max by (site)`). The screens page shows the paths beside Grafana:
<http://localhost:8895/screens#proxy/paths+grafana>

<figure markdown="span">
  ![The screens page, with the standby's Paths view listing the three machines' paths, beside Grafana's dashboard](images/rust-demo/failover.webp#only-dark){ loading=lazy }
  ![The screens page, with the standby's Paths view listing the three machines' paths, beside Grafana's dashboard](images/rust-demo/failover-light.webp#only-light){ loading=lazy }
  <figcaption>After <code>proxy-stop</code>: the standby lists every machine's path, and Grafana's graphs go on</figcaption>
</figure>

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh sockets` | Shows that the gym's machine publishes no port and listens on none, what it uses, and the machines' targets in Prometheus | `docker port` and `docker stats` of the machine, `/proc/net` read from a container on its network, since its image has no shell, and Prometheus's targets API |
| `demo.sh thief <no-cert\|office>` | Has a thief claim to be the office's machine with the gym's token, without the gym's certificate or with it, prints what it and the proxy logged, and removes it | `docker compose up` of `thief-no-cert` or `thief-office`, the machine's own program with other settings, then `rm` |
| `demo.sh proxy-stop` | Stops the primary, and waits until the machines are on the standby | `docker compose stop proxy` |
| `demo.sh proxy-start` | Starts the primary again, and shows that the machines stay on the standby | `docker compose start proxy` |
| `demo.sh standby-restart` | Restarts the standby, and waits until the machines are on the primary | `docker compose restart proxy-standby` |
| `demo.sh reset` | Starts the primary and sends every machine back to it, whatever the scenarios left |  |
| `make tour [PART=n]` | Walks through the guided tour, from part 1 or the one given, pausing before each step |  |
| `make status` | The containers, each proxy's machines, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the screens page, which holds both proxies' dashboards, Grafana, and Prometheus, in the browser |  |

## Next Steps { #going-further }

- The demo's [README](https://github.com/pambrose/prometheus-proxy/tree/master/demos/rust) has its guided tour and lists
  the files that set it up. The machine's code is in `demos/rust/app`.
- [Rust Agent](rust-agent.md) covers the crate the machines use: its settings, how it treats the program, and what the
  JVM agent has that it leaves out.
- [Security](security/index.md) covers what else protects a proxy that strangers can reach, and
  [Proxy Failover](configuration/agent.md#proxy-failover) how agents choose between proxies.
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
    - [Go Demo](go-demo.md): three food trucks, Go programs whose only way out is an HTTP proxy, each with the agent in
      a few lines of its `main`

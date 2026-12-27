# Rust Demo

A self-contained demo of Prometheus Proxy's agent embedded in a Rust program. Three vending machines, at a gym, an
office, and a station, each run the same small program, with no HTTP server. Their operator can't open those buildings'
firewalls, and the machines are in strangers' hands. Each runs the agent in-process: it connects out to the operator's
Prometheus proxy over mutual TLS, with a token for its site, and answers each scrape with the machine's metrics.

The demo shows a machine listening on no port, its metrics in Grafana all the same, a stolen machine that can't pose as
another, and machines that move to a standby proxy by themselves when the first goes down, and come back.

The website's [Rust Demo](https://prometheus-proxy.com/rust-demo/) page walks through it, and
[Rust Agent](https://prometheus-proxy.com/rust-agent/) covers the crate the machines use. The agent in a Go program is
in the [Go demo](../go), and in a JVM app in the [Ktor demo](../ktor), the [Spring Boot demo](../spring-boot), and the
[plain Kotlin demo](../plain-kotlin).

```mermaid
flowchart TB
  subgraph buildings["The customers' buildings: nothing gets in"]
    agent["embedded agent<br/>in each of the three machines"]
    main["vending machine: a Rust program<br/>no HTTP server, no port"]
  end

  subgraph operator["The operator"]
    primary["primary proxy<br/>scrapes :8880<br/>dashboard :8894"]
    standby["standby proxy<br/>scrapes :8881<br/>dashboard :8895"]
    prometheus["Prometheus :9890"]
    grafana["Grafana :3800<br/>Vending Machines dashboard"]
  end

  agent -->|"reads the metrics<br/>in-process"| main
  agent ==>|"gRPC over mutual TLS<br/>outbound only"| primary
  agent -.->|"when the primary<br/>is down"| standby
  prometheus -->|"reads /discovery<br/>scrapes the machines' paths"| primary
  prometheus --> standby
  grafana -->|queries| prometheus

  style buildings stroke:#c0392b,stroke-width:2px,stroke-dasharray:6 4
```

## Quick Start

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, GNU
`make`, and `curl`. Where GNU make is installed as `gmake`, type `gmake` wherever these instructions say `make`.

`make up` runs the latest release's proxy image, from Docker Hub, and builds the machine from the checkout inside
Docker, so it needs no Rust and no JDK. `make up-local` builds the proxy from the checkout too, which needs a JDK 17 or
later.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists
its targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/rust
make up      # builds the machine, starts everything, and prints the screens page's URL
make tour    # walks through the guided tour below, pausing before each step
make down    # stops it and removes its containers and networks
```

The first `make up` pulls the images and builds the machine, which takes a few minutes. After that it starts in under a
minute.

Then open the [screens page](https://prometheus-proxy.com/screens-page/), one browser tab that holds every screen in the
demo, each in a separate tab: both proxies' dashboards, Grafana, and Prometheus. The standby serves it, since the tour
stops the primary. `make open` opens it, and the guided tour's links open in it: <http://localhost:8895/>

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

Each port is the basics demo's plus 800, so the demos can run side by side. If a port is already taken, set its variable
from the table for `make up`, for example `RUST_DEMO_GRAFANA_PORT=3801 make up`. `make up` saves it in `docker/.env`,
which every later command and docker compose read, so you set it once; delete its line there to go back to the default.

Every port binds to `127.0.0.1` only, and the machines publish none. The proxies' dashboards have no authentication, and
Grafana uses its default admin password, so this setup is for a laptop, not for anything shared.

## What's Running

| Service | Role |
|---|---|
| `gym-machine`, `office-machine`, `station-machine` | The vending machines (`app/`): one Rust program, run three times, with `SITE` naming each one. A customer comes every second or two and buys one of the site's two products, and a product that sells out is refilled. The agent runs in the program, and serves one path, `/<site>_machine_metrics`: the sales, the stock, and the cabinet's temperature. |
| `proxy` | The primary proxy, the stock image. It asks every agent for a certificate and a token, and has its service discovery on. Its agent port isn't published on the host; its dashboard is on. |
| `proxy-standby` | The same image, with a config that includes the primary's, so it takes the same machines. It serves the screens page. |
| `prometheus` | One job that reads both proxies' service discovery, and the proxies' own metrics. |
| `grafana` | Opens on the **Vending Machines** dashboard. The project's **Prometheus Proxy** dashboard (`grafana/prometheus-proxy.json`) is linked from its top bar. |

The machines are on one network, `sites`, with the proxies, and Prometheus and Grafana on another, `operator`, with the
proxies too, so nothing but the proxies can reach both.

The machines' tokens are in `docker/compose.yml` and `config/proxy.conf`, and the certificates are the repository's test
ones, in `testing/certs`, one pair for every machine. All of them are public, so this suits a laptop and nothing else;
never reuse them.

## The Machine's Code

The machine's `main` (`app/src/main.rs`) makes the machine, gives the agent its path, and runs the two side by side:

```rust
    // The proxies, the site's token, and the CA to trust, from the environment
    let mut settings = Agent::from_env()?;
    if let Some(dir) = env::var_os("CLIENT_CERT_DIR").map(PathBuf::from) {
        let certificate = read(&dir.join("client.pem"))?;
        settings = settings
            .client_certificate(certificate, read(&dir.join("client.key"))?);
    }
    let path = Path::registry(format!("{site}_machine_metrics"), metrics);
    let agent = settings
        .name(format!("{site}-machine"))
        .path(path.label("site", &site))
        .build()?;

    // The agent has a thread to itself, so nothing else here is async
    let runtime = runtime::Builder::new_current_thread().enable_all().build()?;
    let (stop, stopped) = oneshot::channel::<()>();
    let running = thread::Builder::new()
        .name("prometheus-agent".to_owned())
        .spawn(move || runtime.block_on(agent.run(stopped)))?;

    machine.open(&closing);

    // Has the agent leave the proxy, which drops its path at once
    drop(stop);
    running.join().map_err(|_| "the agent's thread panicked")?;
```

- `Agent::from_env()` reads both proxies, the primary first, the site's token, and the CA to trust from the environment,
  which `docker/compose.yml` sets. `client_certificate()` adds the certificate the machine proves itself with, and its
  key.
- `Path::registry()` serves the machine's `prometheus-client` registry. Its label, `site`, goes to Prometheus through
  the proxy's service discovery.
- `build()` checks the settings, and connects to nothing. When they can't work, as with no proxy set, this machine says
  so and doesn't open.
- `run()` connects, and answers scrapes until the future it's given completes. It's async, and has a thread and a tokio
  runtime to itself, so nothing else in the program is. When it can't connect, or a connection drops, it tries again
  every 3 seconds, and the machine sells on.
- On a SIGTERM the machine finishes its sale. Dropping `stop` then has the agent leave the proxy, which drops its path
  at once.

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to its section under [Guided
Tour](#guided-tour).

| Part | What it shows | Why it matters |
|---|---|---|
| 1. [A machine with no port](#1-a-machine-with-no-port) | A Rust program with no HTTP server and nothing listening is scraped anyway, through the agent its `main` starts | No port to open, secure, or route to |
| 2. [The machines in Grafana](#2-the-machines-in-grafana) | Three machines' metrics, each found through the proxies' service discovery | A Rust agent works with the proxy, its dashboard, and Prometheus as any agent does |
| 3. [A stolen machine](#3-a-stolen-machine) | With the gym's token alone, a thief can't connect. With the gym's certificate too, it connects, and can't have the office's path | One lost machine can't feed you another's numbers |
| 4. [The proxy goes down](#4-the-proxy-goes-down) | The machines move to the standby by themselves and keep selling, and go back when their connections to it end | A proxy can stop with nobody visiting a machine |

## Guided Tour

`make tour` walks through these parts one step at a time, about 10 minutes in all. To follow them here instead, run the
scenario commands from `demos/rust`; each prints what to watch. Leave about a minute between parts so the graphs catch
up.

1. A machine with no port (2 min)
2. The machines in Grafana (2 min)
3. A stolen machine (3 min)
4. The proxy goes down (3 min)

### 1. A Machine with No Port

Three vending machines stand in other people's buildings, behind firewalls their operator can't open. The agent in each
connects out to the operator's proxy, so the machine needs no HTTP server and no open port.

```bash
./demo.sh sockets
```

Compose publishes no port for the gym's machine, and the machine listens on nothing: its only connection is the one its
agent opened, to the proxy. The whole program, agent included, is one file of about 6 MB in an otherwise empty image,
and runs in a few MB of memory. Prometheus scrapes the machine's path through the proxy all the same. Its config names
no machine: its one job for them, `vending`, reads both proxies' service discovery, which lists each path an agent
registered. Prometheus's targets page lists all three: <http://localhost:8895/screens#prometheus/targets>

### 2. The Machines in Grafana

Grafana lands on the **Vending Machines** dashboard: machines scraped, sales a minute, items left, and what the proxies
refused, then each site's sales, its stock, which falls until a product sells out and the machine refills it, and its
cabinet's temperature, and how the scrapes go. Open it in the screens page: <http://localhost:8895/screens#grafana>

The primary's dashboard lists the three machines' agents as it does any agent's, with the identity each one's token
names, the path it serves, and the path's recent scrapes: <http://localhost:8895/screens#primary>

A Rust agent is smaller than the JVM's, and has no dashboard, so the screens page has no tab for it, as it does for the
other demos' agents. [What It Leaves Out](https://prometheus-proxy.com/rust-agent/#what-it-leaves-out) compares the two.

### 3. A Stolen Machine

Anyone can walk off with a vending machine, and with the credentials in it. Here a thief takes the gym's, and claims to
be the office's machine, to feed the operator false sales:

```bash
./demo.sh thief no-cert
./demo.sh thief office
```

- **With the gym's token alone, it can't connect.** The proxies ask each agent for a certificate their CA signed, and
  end the TLS handshake with an agent that has none, before anything else is read, the token included.
- **With the gym's certificate too, it connects, and can't have the office's path.** The token names the agent as `gym`,
  whose paths are `gym_*`. With nothing left to serve, the agent ends its connection, and tries again every 3 seconds.

The office's machine is scraped all the while. The primary's Activity view shows the refusal, with the identity's name:
<http://localhost:8895/screens#primary/activity>

What these checks don't do matters as much:

- **The token decides which paths an agent can have, not the certificate.** The proxy takes any certificate its CA
  signed, whichever machine it was made for. With one token for every site, any machine could pose as any other.
- **The gym's thief can still take the gym's path.** To stop it, remove the gym's identity from `config/proxy.conf`, or
  change its token, and restart both proxies.
- **The demo's credentials are public,** and its machines share one certificate. Give each real machine its own
  [certificate](https://prometheus-proxy.com/security/tls/#creating-certificates) and
  [token](https://prometheus-proxy.com/security/#per-agent-identities-and-path-authorization).

### 4. The Proxy Goes Down

Nobody can reconfigure a machine in a locked building when a proxy fails, so each has the standby's address from the
start, second in its `PROMETHEUS_PROXY`.

```bash
./demo.sh proxy-stop
./demo.sh proxy-start
./demo.sh standby-restart
```

- **`proxy-stop`** stops the primary, which ends the agents' connections. Each tries the primary again, can't connect,
  and moves on to the standby, all within a few seconds. The machines go on selling, and their counters keep counting.
- **`proxy-start`** starts the primary again, and the machines stay on the standby. An agent changes proxies only when
  its connection ends.
- **`standby-restart`** ends those connections. Each agent starts again from the head of its list, and the primary
  answers.

Watch the paths arrive on the standby beside Grafana: <http://localhost:8895/screens#proxy/paths+grafana>

Prometheus follows by itself, since its job reads both proxies' service discovery. That suits this demo, which has no
alerts. A machine that can reach neither proxy is in neither's list, so Prometheus drops its target rather than show it
as down. For machines you alert on, list the targets instead, as
[Scraping an HA Pair](https://prometheus-proxy.com/production/#scraping-an-ha-pair) shows.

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
- [Go demo](../go): three food trucks, Go programs whose only way out is an HTTP proxy, each with the agent in a few
  lines of its `main`

The demos use different ports, so they can run side by side, but each takes memory and CPU: `make down` stops this one
and frees its resources.

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh sockets` | Shows that the gym's machine publishes no port and listens on none, what it uses, and the machines' targets in Prometheus | `docker port` and `docker stats` of the machine, `/proc/net` read from a container on its network, since its image has no shell, and Prometheus's targets API |
| `demo.sh thief <no-cert\|office>` | Has a thief claim to be the office's machine with the gym's token, without the gym's certificate or with it, prints what it and the proxy logged, and removes it | `docker compose up` of `thief-no-cert` or `thief-office`, the machine's own program with other settings, then `rm` |
| `demo.sh proxy-stop` / `proxy-start` | Stops the primary, waiting until the machines are on the standby, and starts it again, which moves none back | `docker compose stop proxy` and `start proxy` |
| `demo.sh standby-restart` | Restarts the standby, and waits until the machines are on the primary | `docker compose restart proxy-standby` |
| `demo.sh reset` | Starts the primary and sends every machine back to it, whatever the scenarios left |  |
| `make tour [PART=n]` | Walks through the guided tour above, from part 1 or the one given, pausing before each step |  |
| `make status` | The containers, each proxy's machines, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the screens page, which holds both proxies' dashboards, Grafana, and Prometheus, in the browser |  |

## How It's Put Together

| File | What it sets up |
|---|---|
| `app/` | The machine: a Cargo package of its own, whose `Cargo.toml` takes the agent from this checkout's `rust/`. `src/main.rs` is its `main`, with the agent, and `src/machine.rs` the machine, its products, and its metrics. |
| `app/Dockerfile` | Builds the machine inside Docker, with the checkout's `rust/` as a second build context, into an image that holds only the program |
| `docker/compose.yml` | The services, their two networks, their ports, their images, and the machines' settings, the two thieves' among them |
| `config/proxy.conf` | The primary's identities, mutual TLS, dashboard, metrics, and service discovery |
| `config/proxy-standby.conf` | The standby's: the primary's, with its scrape address and the screens page's screens |
| `prometheus/prometheus.yml` | One job from both proxies' service discovery, and the proxies' own metrics |
| `grafana/` | The provisioned datasource, dashboard folder, and Vending Machines dashboard |
| `Makefile` | The demo's targets: `make up`, `make up-local`, `down`, `status`, `open`, `tour`, and `logs`, which `make help` lists, and `screenshots`, which it leaves out, since it's for maintaining the site |
| `demo.sh` | Starting, stopping, and the scenarios. It starts the machines once both proxies answer, since one that found only the standby would stay there. Its `NEEDS_RELEASE_AFTER` is the newest release that lacks something the demo shows: until the release the docs give is later and its image is on Docker Hub, `make up` builds the proxy from this checkout, as `make up-local` does, so set it to the latest release on Docker Hub when the demo comes to use something no release has yet |
| `bin/screenshots.sh` | The Rust Demo page's screenshots of the screens page, in the dark and light themes. `make screenshots` builds and starts the demo, waits up to six minutes so Grafana's graphs have some history, and nothing of an earlier tour in it, takes the dashboard, stops the primary for the second shot, and sends the machines back to it, and writes the shots to `website/prometheus-proxy/docs/images/rust-demo/` (needs Chrome, ImageMagick 7, and `cwebp`). While checking a change, `SKIP_HISTORY_WAIT=1` skips the wait, and `WAIT_SECS` sets how long each wait for the scene may take before the script fails (default 150) |

From the repository root, `make check-rules` validates the Prometheus config with promtool, `ConfigFileKeysTest` checks
every key in `config/` against `config/config.conf`, and `make rust-demo-check`, which CI runs, lints the machine and
runs its tests against this checkout's agent, so a change to the agent's API that breaks it fails the build.

## Troubleshooting

- **`port is already allocated`**: another service holds the port. Move it with the variables above.
- **The first `make up` is slow**: it downloads and compiles the machine's crates to build it; Docker keeps them, so the
  next build takes seconds.
- **The machines are on the standby**: they go back to the primary only when their connections to the standby end, as
  they do with `./demo.sh reset`, or `./demo.sh standby-restart` once the primary is running.
- **No machine in Prometheus's targets**: Prometheus reads the proxies' service discovery every 5 seconds. Give it ten
  seconds, see which proxy the machines are on with `make status`, or read `make logs SERVICE=gym-machine`.
- **A scenario left things in an odd state**: `./demo.sh reset` starts the primary, removes a thief, and sends the
  machines home. For a clean slate, `make down && make up`.
- The proxies log a warning at startup that their dashboards have no authentication. That's expected here, and is why
  every port binds to `127.0.0.1`.

# Ktor Demo

A self-contained demo of Prometheus Proxy's agent embedded in an app. A coffee shop, a small Ktor app with built-in
customers, runs the agent inside its JVM. The agent connects to a proxy, and Prometheus and Grafana sit beside the
proxy, as they would on a proxy host in the cloud. The demo runs on one laptop and shows the app's metrics reaching
Grafana with no port opened for them. It also shows the agent's dashboard, served from inside the app, relayed through
the proxy and direct on a separate port, a rush, a failure that fires an alert, a deploy that hands the agent's paths
to the new version, the proxy going away while the app keeps serving, and secrets that come from the environment.

It's the setup the website's [Cloud Platforms](https://prometheus-proxy.com/cloud-platforms/) page
describes, on one machine, and the website's
[Ktor Demo](https://prometheus-proxy.com/ktor-demo/) page walks through it with screenshots.
Standalone agents behind a firewall, with the proxy's dashboard, are in the [basics demo](../basics).

```mermaid
flowchart TB
  subgraph platform["The app's platform: nothing published for Prometheus"]
    lb["load-balancer :8390<br/>the shop's one address"]
    subgraph app["coffee-shop: one container, one JVM"]
      ktor["Ktor app<br/>no /metrics"]
      agent["embedded agent, Ktor plugin<br/>config built in memory<br/>dashboard :8395"]
    end
    next["coffee-shop-next<br/>version 1.1, started<br/>by a deploy<br/>agent dashboard :8396"]
  end

  subgraph host["The proxy host"]
    proxy["proxy<br/>TLS from PEM variables<br/>scrapes :8380, dashboard :8394"]
    prometheus["Prometheus :9390"]
    grafana["Grafana :3300<br/>Coffee Shop dashboard"]
  end

  lb -->|"1.0, or 1.1 once<br/>1.0 has stopped"| ktor
  lb -.-> next
  agent -->|"reads its registry in-process"| ktor
  agent ==>|"gRPC over TLS, with a token,<br/>outbound only"| proxy
  next -.-> proxy
  prometheus -->|"scrapes /coffee_shop_metrics<br/>through the proxy"| proxy
  grafana -->|queries| prometheus

  classDef started stroke-dasharray: 5 5
  class next started
  style platform stroke:#c0392b,stroke-width:2px,stroke-dasharray:6 4
```

## Quick Start

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, GNU
`make`, and `curl`. Where GNU make is installed as `gmake`, type `gmake` wherever these instructions say `make`.

`make up` runs the latest release's proxy image, from Docker Hub, and builds the coffee shop inside Docker against the
latest release's library, from Maven Central, so it needs no JDK. Until a release with everything the demo shows is
on Docker Hub, it builds from the checkout instead, which needs a JDK 17 or later, as `make up-local` always does.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists
its targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/ktor
make up      # builds the coffee shop, starts everything, and prints the screens page's URL
make tour    # walks through the guided tour below, pausing before each step
make down    # stops it and removes its containers and network
```

The first `make up` pulls the images and builds the coffee shop, which takes a few minutes. After that it starts in
under a minute.

Then open the proxy's [screens page](https://prometheus-proxy.com/screens-page/), one browser tab that holds every
screen in the demo, each in a separate tab: the proxy's dashboard, the coffee shop, the agent's `/debug` page,
Prometheus, Grafana, and each version's relayed agent dashboard, which the proxy shows through the agent's connection,
marked with a signal, 1.1's after a deploy. `make open` opens it, and the guided tour's links open in it:
<http://localhost:8394/>

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8394/> | `KTOR_DEMO_DASHBOARD_PORT` |
| The coffee shop, through its load balancer | <http://localhost:8390> | `KTOR_DEMO_APP_PORT` |
| Proxy dashboard | <http://localhost:8394/dashboard> | `KTOR_DEMO_DASHBOARD_PORT` |
| Grafana (no sign-in needed; admin / admin to edit) | <http://localhost:3300> | `KTOR_DEMO_GRAFANA_PORT` |
| Prometheus | <http://localhost:9390> (alerts at `/alerts`) | `KTOR_DEMO_PROMETHEUS_PORT` |
| The coffee shop's metrics, through the proxy | <http://localhost:8380/coffee_shop_metrics> | `KTOR_DEMO_PROXY_PORT` |
| The coffee shop agent's direct dashboard | <http://localhost:8395/dashboard> | `KTOR_DEMO_AGENT_DASHBOARD_PORT` |
| Version 1.1's agent's direct dashboard, after `./demo.sh deploy` | <http://localhost:8396/dashboard> | `KTOR_DEMO_NEXT_AGENT_DASHBOARD_PORT` |
| The agent's `/debug` page, on its admin port | <http://localhost:8393/debug> | `KTOR_DEMO_AGENT_ADMIN_PORT` |

Each port is the basics demo's plus 300, so the demos can run side by side. If a port is already taken, set its variable
from the table for `make up`, for example `KTOR_DEMO_GRAFANA_PORT=3301 make up`. `make up` saves it in `docker/.env`,
which every later command and docker compose read, so you set it once; delete its line there to go back to the default.

Every port binds to `127.0.0.1` only. The dashboards and the agent's admin endpoints have no authentication, the coffee
shop's knobs need none, and Grafana uses its default admin password, so this setup is for a laptop, not for anything
shared.

## What's Running

| Service | Role |
|---|---|
| `coffee-shop` | The app, version 1.0 (`app/`): a Ktor server whose built-in customers order over HTTP, and whose baristas brew from a queue. Its metrics, with Ktor's HTTP and the JVM's, are in a Micrometer registry, and it serves no `/metrics`. The prometheus-proxy agent runs inside it, installed with the [Ktor plugin](https://prometheus-proxy.com/ktor-plugin/) from settings the app builds in memory from its environment, and reads the registry in-process. Its admin endpoints, `/debug` among them, are on port 8393, for debugging it, and its direct [agent dashboard](https://prometheus-proxy.com/agent-dashboard/) on port 8395. |
| `coffee-shop-next` | Not started by default. A deploy (`demo.sh deploy` or `finish-deploy`) starts version 1.1 of the same image beside 1.0, as a rolling deploy does. Its agent's direct dashboard is on port 8396. |
| `load-balancer` | Caddy (`config/Caddyfile`), the coffee shop's one address, on port 8390, as a platform's load balancer is. It sends every request to 1.0, or to 1.1 once `finish-deploy` has stopped 1.0, so the status page, the order counter, and the knobs keep answering at the same URL through a deploy. |
| `proxy` | The stock proxy image, which takes its TLS certificate and key, and the agents' token, from environment variables, with none of them in a file. Its agent port is reachable only on the compose network; its dashboard is on. |
| `prometheus` | Scrapes the coffee shop's paths through the proxy every 5s, and the proxy's own metrics. It loads the project's alerting rules (`grafana/alerts.yml`) and the coffee shop's (`prometheus/ktor-alerts.yml`). |
| `grafana` | Opens on the **Coffee Shop** dashboard. The project's **Prometheus Proxy** and **Prometheus Agents** dashboards (`grafana/*.json`) are linked from its top bar. |

The secrets, the proxy's certificate and key, the certificate its agents trust, and the token, are in `docker/.env`,
which `make up` writes the first time it runs, beside any port you moved, and docker compose reads. The certificates
are the repository's test ones (`testing/certs`), which are public, so this suits a laptop and nothing else; the Cloud
Platforms page shows how to make your own.

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to its section under [Guided
Tour](#guided-tour).

| Part | What it shows | Why it matters |
|---|---|---|
| 1. [An app with the agent embedded, and no port open for Prometheus](#1-an-app-with-the-agent-embedded-and-no-port-open-for-prometheus) | The app serves no `/metrics`; the agent inside it reads its registry and sends the metrics out to the proxy | An app on ECS, Cloud Run, or Azure Container Apps is scraped with no port open |
| 2. [Relayed and direct agent dashboards, served from inside the app](#2-relayed-and-direct-agent-dashboards-served-from-inside-the-app) | The agent's dashboard, served from inside the app, relayed through the proxy and direct on a separate port, and Scrape now reading the registry on demand | The agent's side of its connection, turned on from the environment with no rebuild |
| 3. [The coffee shop's metrics in Grafana, and an alert](#3-the-coffee-shops-metrics-in-grafana-and-an-alert) | The app's business metrics, Ktor's and the JVM's, the embedded agent on the dashboard the project ships, and a rush that fires an alert | Framework and runtime metrics come for free, the agent needs no separate tooling, and the app's own metrics drive alerts through the proxy |
| 4. [A deploy hands the path to the new version](#4-a-deploy-hands-the-path-to-the-new-version) | Version 1.1's agent takes the path from 1.0's, with no gap in the graphs, and 1.0's takes it back when the deploy is rolled back | A deploy needs no change to Prometheus, and a failed one gives the path back |
| 5. [The agent's admin endpoints, for debugging it](#5-the-agents-admin-endpoints-for-debugging-it) | `/ping`, `/version`, `/healthcheck`, `/threaddump`, and `/debug`, turned on from the environment | Tools for an agent that won't connect or scrape, with no rebuild |
| 6. [The proxy goes away, and the shop keeps serving](#6-the-proxy-goes-away-and-the-shop-keeps-serving) | The shop keeps serving and its `/healthcheck` stays healthy while the proxy is down, and the agent reconnects | A proxy outage never becomes an app outage |
| 7. [The secrets come from the environment](#7-the-secrets-come-from-the-environment) | The app's token and certificate, and the proxy's, come from environment variables rather than files | It fits platforms that pass secrets as environment variables |

## Guided Tour

`make tour` walks through these seven parts one step at a time, about 20 minutes in all. To follow them here instead,
run the scenario commands from `demos/ktor`; most print what to watch. Leave about a minute between parts so the graphs
catch up.

### 1. An App with the Agent Embedded, and No Port Open for Prometheus

An app on a platform such as ECS, Cloud Run, or Azure Container Apps can't be scraped by a Prometheus outside the
platform without opening its metrics to the internet. Here the agent runs inside the app instead, and connects out to
the proxy.

- Open the coffee shop, <http://localhost:8394/screens#coffee-shop>. Its status page shows the queue, the baristas on
  shift, and the drinks served so far.
- Look for its metrics, then read them through the proxy:

  ```bash
  ./demo.sh peek
  ```

  The coffee shop has no `/metrics`, so it answers 404. The agent reads the app's registry in-process, so Prometheus
  scrapes the proxy at `/coffee_shop_metrics` and needs no password, port, or way into the app.
- Read the code that embeds the agent, `installPrometheusAgent` in `app/src/main/kotlin/coffeeshop/PrometheusAgent.kt`.
  It installs the Ktor plugin with the registry that Ktor's metrics and the shop's share, at `coffee_shop_metrics`. Its
  `agent { }` block names the agent after the app's version, reads the proxy, the token, and the certificate from the
  environment with `fromEnvironment()`, and serves the agent's own metrics with `agentMetricsAt()`. The plugin starts
  the agent once the app has loaded, and stops it as the server stops; without `PROMETHEUS_PROXY`, the agent stays off.
  [Where the Agent Is Configured](https://prometheus-proxy.com/ktor-demo/#where-the-agent-is-configured) walks through
  it.
- Open the proxy dashboard, <http://localhost:8394/screens#proxy>. One agent is connected, `coffee-shop-1.0`, named
  after the app's version, with two paths: the coffee shop's metrics, and the agent's own. It connected to the proxy
  over TLS.

### 2. Relayed and Direct Agent Dashboards, Served from inside the App

The proxy's dashboard shows only what reaches the proxy. The agent has a
[dashboard](https://prometheus-proxy.com/agent-dashboard/) too, from inside the app, that shows its side: its
connection, each path's registration, its scrapes as it saw them, and what it did, in order. The screens page shows it
as a relayed agent dashboard, through the agent's connection, in a tab named after the agent, marked with a signal.

- Open it: <http://localhost:8394/screens#coffee-shop-1-0>

  Its **Paths** view lists the agent's two paths, each with a green light; select one and its header reads
  `registered`: the proxy routes its scrapes to this agent. Beside each are the status of its last scrape and a strip
  of its recent scrapes, which fills as Prometheus scrapes every five seconds.
- Select `coffee_shop_metrics`. Its target is `in-process`, the app's registry, which the agent reads itself, and
  **Recent scrapes** lists the scrapes Prometheus asked for, newest first. **Scrape now** reads the registry at once,
  from inside the app, and shows the status, the size, the metric families and samples, and the start of the body. It
  works whether or not the proxy has the path, so when a path doesn't scrape, it tells you whether the agent can read
  the app's metrics.
- The **Connection** view reads `connected`, to `proxy:50051`, over TLS, with its token set, and when the agent can't
  reach the proxy, it says why: <http://localhost:8394/screens#coffee-shop-1-0/connection>
- The **Settings** view lists the settings the agent resolved, its token shown only as set:
  <http://localhost:8394/screens#coffee-shop-1-0/settings>
- The **Activity** view lists what the agent did, newest first: the two paths `registered`, above `connected`. If the
  agent tried before the proxy was listening, a `connect failed` sits below them. Open it at
  <http://localhost:8394/screens#coffee-shop-1-0/activity>
- Open the direct agent dashboard, the same dashboard on a separate port, which the agent serves too:
  <http://localhost:8395/dashboard>

The relayed agent dashboard needs nothing from the app: the proxy turns agent screens on (`agentScreens` in
`config/proxy.conf`), and an agent shows its dashboard there unless `setting("dashboard.showOnProxy", false)`, in the
plugin's `agent { }`, says not to. The coffee shop's environment also serves a direct agent dashboard, on a separate
port, which part 6 reads while the proxy is down, where the relayed one can't, with nothing in its code:
`DASHBOARD_ENABLED: "true"` in the `x-coffee-shop-env` block of `docker/compose.yml`, for both versions, and a
`DASHBOARD_PORT` for each, 8395 for 1.0 and 8396 for 1.1, which the agent reads itself. Turning it off, or on again,
takes a restart and no new build. In code, `dashboard(port = 8395)` in the plugin's `agent { }` does the same, though
the environment overrides it. It has no login unless `DASHBOARD_PASSWORD` sets one, so the demo publishes it on
`127.0.0.1`; on a platform, its port would stay on the internal network. The website's
[Agent Dashboard](https://prometheus-proxy.com/agent-dashboard/#direct-and-relayed-agent-dashboards) page compares the
direct and relayed agent dashboards.

### 3. The Coffee Shop's Metrics in Grafana, and an Alert

Open Grafana, <http://localhost:8394/screens#grafana>. It lands on the **Coffee Shop** dashboard.

- **The coffee shop, scraped through its embedded agent**: the shop right now, drinks served a minute, the queue, the
  baristas, the rush, the espresso machine, whether the last scrape through the proxy succeeded, whether the agent is
  connected to the proxy, and the days left on the certificate it trusts the proxy by, then drinks by type, orders by
  outcome, the queue against the baristas, brew time, and the order counter's HTTP statuses.
- **The app and its runtime**: Ktor's HTTP latency and the JVM's heap, from Micrometer, as any Ktor app has, and how
  long each scrape through the proxy took.
- The **Prometheus Agents** link opens the project's agents dashboard, which shows the embedded agent like any other.

Then start a rush:

```bash
./demo.sh rush          # customers order three times as often
./demo.sh calm          # ends the rush
```

Put the status page beside Grafana, <http://localhost:8394/screens#coffee-shop+grafana>. The queue climbs on the
status page and in **Queue and baristas**, and once it has passed 30 for 15 seconds, `CoffeeQueueBacklog` fires on
Prometheus's alerts page, <http://localhost:8394/screens#prometheus/alerts>, from the queue the agent sent through the
proxy. The proxy and the agent are untouched: the app's metrics report its trouble, as any app's do.
`./demo.sh baristas 8` drains the queue, and `./demo.sh break-machine` fails the espresso drinks and fires
`CoffeeShopErrors`, which `fix-machine` resolves; the [Scenario Reference](#scenario-reference) lists them.

### 4. A Deploy Hands the Path to the New Version

```bash
./demo.sh deploy          # starts version 1.1 beside 1.0, which keeps running
./demo.sh rollback        # removes 1.1, as after a failed deploy: 1.0's agent takes the paths back
./demo.sh finish-deploy   # deploys again, to the end: starts 1.1, then stops 1.0
./demo.sh rollback        # puts 1.0 back, so the tour can be run again
```

Version 1.1's agent registers the same paths with the same token, and the proxy gives each path to the newer
registration and tells 1.0's agent, which logs a warning that `deploy` prints. 1.0 keeps running, and its agent stays
connected without paths: its dashboard shows them as `retrying`, taken over by `coffee-shop-1.1`. On the proxy
dashboard, `coffee-shop-1.1` has the paths, and in Grafana the graphs go on without a gap, since each version's
customers order from inside its app. In your own app, requests the old version still serves go unscraped until the new
one gets them, as
[Cloud Platforms](https://prometheus-proxy.com/cloud-platforms/#what-the-app-platform-must-give-it) says.

The shop puts its version on every metric, as a `version` label, which `coffeeShop` in
`app/src/main/kotlin/coffeeshop/Main.kt` sets, and the graphs add up both versions' series. The label matters when a
deploy is rolled back: without it, Prometheus would take 1.0's counts, coming back where 1.1's low ones were, for that
many new orders. The website's
[Cloud Platforms](https://prometheus-proxy.com/cloud-platforms/#a-label-for-each-instance) page says which label to give
your own app's metrics.

The first `rollback` removes 1.1, as a failed deploy's new version goes, and 1.0's agent takes the paths back within
seconds, which it logs. `finish-deploy` then starts 1.1 again and stops 1.0, as the end of a deploy does: the coffee
shop's page, at the same address, now reads Version 1.1, since its load balancer sends requests to 1.0 while it runs
and to 1.1 once it has stopped. The last `rollback` starts 1.0, whose agent takes the paths from 1.1's, and removes 1.1.

Each version's agent has a dashboard, inside its app, relayed in a separate tab on the screens page, which
comes as the agent connects. 1.1's lists the two paths registered, at <http://localhost:8394/screens#coffee-shop-1-1>.
1.0's stops with its app, its tab turning red, and the last rollback's new 1.0 takes the tab back, its dashboard
starting over.

### 5. The Agent's Admin Endpoints, for Debugging It

When an embedded agent doesn't connect, or a path doesn't scrape, its admin endpoints show what it's doing. The coffee
shop's environment turns them on with `ADMIN_ENABLED`, and its `/debug` page with `DEBUG_ENABLED`, with nothing in its
code. The agent reads them itself, from the `x-coffee-shop-env` block of `docker/compose.yml`:

```yaml
ADMIN_ENABLED: "true"     # its admin endpoints, on port 8093, published on 127.0.0.1:8393
DEBUG_ENABLED: "true"     # adds /debug
```

The agent's own metrics, which the **Prometheus Agents** dashboard reads, need no port: the app's code serves them, in
`PrometheusAgent.kt`, at the proxy's `/coffee_shop_agent_metrics`, with `agentMetricsAt`.

```bash
./demo.sh debug
```

It calls each endpoint and shows what it answered:

| Endpoint | What it answers |
|---|---|
| `/ping` | `pong`, while the agent is running, for a liveness probe |
| `/version` | The agent's version, release date, and build time, as JSON |
| `/healthcheck` | The agent's health checks, as JSON: its health, not its connection, so it stays healthy while the proxy is down |
| `/threaddump` | Every thread in the coffee shop's JVM, the app's as well as the agent's |
| `/debug` | Only with `DEBUG_ENABLED`: the agent's name, the ID the proxy gave it when it connected, which is empty while it isn't connected, the proxy it's connected to or trying, and each path with the URL it scrapes, or `in-process` for the app's registry |

When a path doesn't scrape, its URL on `/debug` is the first thing to check: <http://localhost:8394/screens#debug>. The
next part comes back to it, with the proxy down, at its address.

Turn them off once the agent works, since the admin port has no authentication and `/threaddump` shows the app's
threads: take `ADMIN_ENABLED` and `DEBUG_ENABLED` out of the app's environment and restart it, with no new build, and
set them again when you need to look. `ADMIN_PORT` moves the port. In code, `setting("admin.enabled", true)` and
`setting("admin.debugEnabled", true)` do the same, though the environment overrides them. The website's
[Debugging an Embedded Agent](https://prometheus-proxy.com/embedded-debugging/#admin-and-debug-endpoints) page shows how
to turn them on in your own app.

### 6. The Proxy Goes Away, and the Shop Keeps Serving

A health check that restarted the app whenever the proxy was down would turn a proxy outage into an app outage. The
agent's `/healthcheck` reports the agent itself, not its connection, and the app never waits on its agent, so the shop
keeps serving and stays healthy while its metrics stop.

```bash
./demo.sh proxy-stop
./demo.sh order         # an order still goes through
./demo.sh debug         # the agent's AgentId is empty, and its /healthcheck still healthy
./demo.sh proxy-start   # once CoffeeShopDown has fired
```

The agent retries in the background, and the app's requests never wait on it. Grafana's **Scrape** turns Down,
**Agent** reads Disconnected, its graphs stop, and `CoffeeShopDown` fires. The screens page is the proxy's, so until
the proxy is back, a link into it can't load, and this part gives each screen's address. The agent's `/debug` page
shows an empty AgentId, since the agent has lost its connection, and the proxy it keeps trying, while its
`/healthcheck` still reads healthy: <http://localhost:8393/debug>

The direct agent dashboard, which answers while the proxy is down, where the relayed one can't, reads the outage as any
agent's does: its **Connection** view turns `failing`, with the error the agent's last try to reach `proxy:50051` got,
at <http://localhost:8395/dashboard/connection>, and its **Activity** view tells the outage in order once the proxy is
back. The basics demo's part 9 walks through both, in
[A Refused Path, a Lost Proxy](https://prometheus-proxy.com/basics-demo/#an-agents-own-dashboard-shows-a-refused-path-and-a-lost-proxy).

Once the proxy is back, the agent reconnects within a few seconds and registers its paths again, `/debug` shows the
AgentId the proxy gave it, and the graphs resume, with a gap for the time the proxy was down.

### 7. The Secrets Come from the Environment

```bash
./demo.sh secrets
```

It lists the coffee shop's and the proxy's secrets by name, and shows that the app's container holds no config file.
The app builds its agent's settings in code, in the Ktor plugin's `agent { }` block, where `fromEnvironment()` reads
them from its `PROMETHEUS_` variables, so the token and the certificate it trusts never sit in a file
(`app/src/main/kotlin/coffeeshop/PrometheusAgent.kt`). The proxy is the stock image, which has no shell to write a
variable to a file, and takes its certificate and key as PEM, base64-encoded, in `CERT_CHAIN_PEM` and
`PRIVATE_KEY_PEM`. It logs only whether each is set.

Grafana's **Certificate** stat, at the end of the Coffee Shop dashboard's top row, counts the days left on the CA
certificate the agent trusts the proxy by, from `agent_tls_cert_expiry_timestamp_seconds`, which the agent
reports for each TLS collection it's given, from a PEM in its environment as from a file. The demo's test
certificates last until 2126, so it's green. It turns orange under 30 days, and red under 14, when Prometheus's
`AgentTlsCertExpiringSoon` alert warns of it.

That's the tour. The website's [Cloud Platforms](https://prometheus-proxy.com/cloud-platforms/) page sets up the same
thing for real, with the app on ECS, Cloud Run, or Azure Container Apps and the proxy on AWS, GCP, Azure,
DigitalOcean, or Railway. The other demos, in the order the website's [Demos](https://prometheus-proxy.com/demos/) page
gives them:

- [Basics demo](../basics): the whole system on one machine, the proxy and its dashboard, three agents behind a
  simulated firewall, Prometheus, and Grafana
- [Network demo](../network): a simulated WAN between the agents and the proxies, and what a far, thin, dead, flaky, or
  missing link does
- [nginx demo](../nginx): nginx between the agents and the proxy, its stream timeouts, its reloads, and TLS ended on one
  port
- [Kubernetes demo](../kubernetes): the Helm charts on two kind clusters, with Kubernetes doing the operating and the
  target cluster exposing nothing
- [Spring Boot demo](../spring-boot): a roastery, a Spring Boot app in Java whose agent the starter starts from
  properties
- [Plain Kotlin demo](../plain-kotlin): a bakery's ovens, workers with no framework or HTTP server, each reading its
  metrics in-process
- [Go demo](../go): three food trucks, Go programs whose only way out is an HTTP proxy, each with the agent in a few
  lines of its `main`
- [Rust demo](../rust): three vending machines, Rust programs in other people's buildings, which prove who they are and
  move to a standby proxy by themselves

The demos use different ports, so they can run side by side, but each takes memory and CPU: `make down` stops this one
and frees its resources.

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh peek` | Looks for the coffee shop's `/metrics`, which it doesn't have, then reads its metrics through the proxy | `curl` of the app's `/metrics`, then of the proxy's `/coffee_shop_metrics` |
| `demo.sh order [drink]` | Orders a drink at the counter (default `latte`) | `POST /orders?drink=<drink>` |
| `demo.sh rush` | Customers order three times as often | `POST /admin/rush?on=true` |
| `demo.sh baristas <count>` | Puts this many baristas on shift (1 to 12) | `POST /admin/baristas?count=<count>`: one sent home finishes the drink in hand |
| `demo.sh calm` | Ends the rush, and keeps three baristas | `POST /admin/rush?on=false` and `/admin/baristas?count=3` |
| `demo.sh break-machine` / `fix-machine` | Every espresso drink fails, or is served again | `POST /admin/machine?broken=true` / `false` |
| `demo.sh deploy` / `finish-deploy` | Starts version 1.1 beside 1.0, which keeps running, or stops 1.0 to finish the deploy, starting 1.1 first when none is under way | `deploy` starts `coffee-shop-next` (compose profile `deploy`), whose agent takes the paths; `finish-deploy` stops `coffee-shop`, and the load balancer sends the shop's requests to 1.1 |
| `demo.sh rollback` | Puts 1.0 back, and removes 1.1 | During a deploy, removes `coffee-shop-next`, and 1.0's agent takes its paths back; after one, starts `coffee-shop`, whose agent takes them from 1.1's, then removes `coffee-shop-next` |
| `demo.sh proxy-stop` / `proxy-start` | Stops or starts the proxy | `docker compose stop` / `start proxy`: the agent retries every 3 seconds until it's back |
| `demo.sh debug` | Calls each of the agent's admin endpoints, and shows its `/debug` page | `curl` of `/ping`, `/version`, `/healthcheck`, `/threaddump`, and `/debug` on the agent's admin port, which the coffee shop's environment turns on |
| `demo.sh secrets` | Shows where the secrets come from | The names of the app's and the proxy's variables, and the app's container's files |
| `make tour [PART=n]` | Walks through the guided tour above, from part 1 or the one given, pausing before each step |  |
| `make status` | The containers, the coffee shop's state, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the proxy's screens page, which holds the coffee shop, every dashboard, Prometheus, and Grafana, in the browser |  |

The drinks are `espresso`, `latte`, `cappuccino`, `mocha`, `tea`, and `cold-brew`; the first four need the espresso
machine.

## How It's Put Together

| File | What it sets up |
|---|---|
| `app/` | The coffee shop: a separate Gradle project, outside the repository's build, which reads the repository's version catalog (`settings.gradle.kts`). `Main.kt` is the Ktor module and its routes, `CoffeeShop.kt` the queue and baristas, `Customers.kt` the customers, who order over HTTP, `ShopMetrics.kt` its Micrometer meters, and `PrometheusAgent.kt` the embedded agent, started from a config built in memory. With `-PlocalProxy` it builds against this checkout's library (a composite build), as `make up-local` and CI do. |
| `app/Dockerfile` | Builds the coffee shop's image: compiled inside Docker against the latest release (`make up`), or from the build on the host (`make up-local`) |
| `docker/compose.yml` | The services, their ports, their images, and the secrets they read from `docker/.env`; the coffee shop's environment also turns on its agent's admin endpoints, `/debug`, and dashboard |
| `config/proxy.conf` | The proxy's dashboard and metrics; its TLS and token come from the environment |
| `config/Caddyfile` | The load balancer: 1.0 first, then 1.1, retrying a request whose version has gone |
| `prometheus/prometheus.yml` | The coffee shop's two paths through the proxy, and the proxy's own metrics |
| `prometheus/ktor-alerts.yml` | `CoffeeShopDown`, `CoffeeShopErrors`, and `CoffeeQueueBacklog` |
| `grafana/` | The provisioned datasource, dashboard folder, and Coffee Shop dashboard |
| `Makefile` | The demo's targets: `make up`, `make up-local`, `down`, `status`, `open`, `tour`, and `logs`, which `make help` lists, and `screenshots`, which it leaves out, since it's for maintaining the site |
| `demo.sh` | Starting, stopping, and the scenarios. It writes the secrets to `docker/.env` the first time the demo starts, and saves there any port moved for `make up`. Its `NEEDS_RELEASE_AFTER` is the newest release that lacks something the demo shows: until the release the docs give is later and its images are on Docker Hub, `make up` builds from this checkout, as `make up-local` does, so set it to the latest release on Docker Hub when the demo comes to use something no release has yet |
| `bin/screenshots.sh` | The Ktor Demo page's screenshots, the proxy's screens page among them, in the dark and light themes. `make screenshots` builds and starts the demo, waits three minutes so Grafana's graphs have some history, plays the scenarios, and writes them to `website/prometheus-proxy/docs/images/ktor-demo/` (needs Chrome, ImageMagick 7, and `cwebp`). While checking a change, `SKIP_HISTORY_WAIT=1` skips the wait, and `WAIT_SECS` sets how long each wait for a scene may take before the script fails (default 150) |

From the repository root, `make check-rules` validates the Prometheus config and both rule files with promtool,
`ConfigFileKeysTest` checks every key in `config/proxy.conf` against `config/config.conf`, and CI builds the coffee
shop against the checkout (`./gradlew -p demos/ktor/app -PlocalProxy build`), so a change to the library's API
that breaks it fails the build.

## Troubleshooting

- **`port is already allocated`**: another service holds the port. Move it with the variables above, once: `make up`
  saves it.
- **The first `make up` is slow**: it downloads Gradle's dependencies to build the coffee shop; Docker keeps them, so
  the next build takes seconds.
- **The proxy dashboard shows no agent**: the coffee shop's agent connects a few seconds after the proxy starts. Give it
  ten seconds, or run `make logs SERVICE=coffee-shop`, or check the Connection view of the direct agent dashboard, which
  answers whether or not the agent is connected, for the proxy it's trying and why it can't connect:
  <http://localhost:8395/dashboard/connection>
- **A scenario left things in an odd state**: `./demo.sh calm`, `fix-machine`, `rollback`, and `proxy-start` undo every
  scenario. For a clean slate, `make down && make up`.
- **New secrets**: delete `docker/.env`, and the next `make up` writes a new one, with a new token. Set any port you had
  moved again for that `make up`.
- The proxy logs a warning at startup that its dashboard has no authentication. That's expected here, and is why
  every port binds to `127.0.0.1`.
- The coffee shop logs a warning at startup that its agent's direct dashboard has no authentication and listens on all
  interfaces. Inside the container it has to, for Docker to publish its port, which binds to `127.0.0.1` on the host.

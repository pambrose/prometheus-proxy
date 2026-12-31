---
icon: lucide/leaf
---

# Spring Boot Demo

The repository ships a demo of the agent [embedded](embedded-agent.md) in a Spring Boot app written in Java: a
roastery, which roasts the coffee shop's beans, runs the agent inside its JVM, started by the
[Spring Boot starter](spring-boot-starter.md) from a few properties. The agent reads the app's metrics from its
Micrometer registry, in-process, and sends them to a proxy, which Prometheus scrapes.

It shows what's particular to Spring Boot:

- the agent's lifecycle with the app's;
- the agent's connection in Actuator's health;
- the app's metrics served with no `/actuator/prometheus` endpoint;
- the versions of the agent's libraries that Spring Boot's dependency management picks;
- a graceful shutdown that takes the agent down first.

The agent's direct [dashboard](agent-dashboard.md) is on too, turned on by the environment with no change to the
roastery, and shows the proxy stopping and starting again from the agent's side.

The [Ktor Demo](ktor-demo.md)'s coffee shop shows the rest with an app in Kotlin.

``` mermaid
%%{init: {'flowchart': {'curve': 'linear'}}}%%
graph TB
  accTitle: The Spring Boot Demo's containers
  accDescr {
    Outside the firewall, on the proxy host, Prometheus on port 9490 scrapes /roastery_metrics through the proxy,
    dashboard 8494. Inside the firewall, in the roastery, one container and one JVM, the agent the Spring Boot starter
    runs, dashboard 8495, reads the app's metrics registry in-process and connects out to the proxy over gRPC with TLS
    and a token.
  }
  P[Prometheus :9490] -->|scrapes /roastery_metrics| Proxy[Proxy, dashboard :8494]
  %% The agent connects out to the proxy, so its arrow points up, into the proxy. Mermaid has no reverse arrow, and an
  %% Agent --> Proxy edge pinned under the proxy by an invisible link drew a second edge beside it, which bent this
  %% one. A two-headed edge keeps the proxy above the agent on one straight line, and the linkStyle below (this is
  %% edge 1, counting from 0) drops its arrowhead at the agent's end.
  Proxy <-->|gRPC over TLS, with a token, outbound only| Agent[embedded agent, run by the Spring Boot starter, dashboard :8495]
  Agent -->|reads its metrics registry in-process| App[roastery: Spring Boot, Micrometer]

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge. Mermaid's subGraphTitleMargin moved the titles down without growing the zones, and moved the
  %% edges' labels onto their arrowheads.
  subgraph host ["<br>Outside Firewall<br>Proxy host"]
    P
    Proxy
  end

  %% The roastery's zone sits inside the firewall's. The gRPC edge runs up the middle, where Mermaid centers a zone's
  %% title, so the title-start class sets the firewall's title in the gap beside the edge (javascripts/diagrams.js), as
  %% on the home page. The firewall class draws the firewall's zone's edge in the accent, and product the proxy's and
  %% the agent's boxes.
  subgraph inside ["<br>Inside Firewall"]
    subgraph roastery ["<br>roastery: one container, one JVM"]
      Agent
      App
    end
  end

  linkStyle 1 marker-end:none
  class inside title-start
  class inside firewall
  class Proxy,Agent product
```

## Running It

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, GNU
`make`, and `curl`, as the [Demos](demos/index.md) page says.

`make up` runs the latest release's proxy image, from Docker Hub, and builds the roastery inside Docker with Maven,
against the latest release's library, from Maven Central, so it needs no JDK or Maven. `make up-local` builds the
library, the proxy, and the roastery from the checkout, which takes a JDK 17 or later and Maven 3.9 or later. Until a
release with everything the demo shows is on Docker Hub, `make up` builds from the checkout too, as `make up-local`
does.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists
its targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/spring-boot
make up      # builds the roastery, starts everything, prints the screens page's URL
make tour    # walks through the guided tour, pausing before each step
make down    # stops it and removes its containers and network
```

The first `make up` pulls the images and builds the roastery, which takes a few minutes. After that it starts in under
a minute.

Then open the proxy's [screens page](screens-page.md#screens), <http://localhost:8494/>, one browser tab that holds
every screen in the demo, each in a separate tab: the proxy's dashboard, the roastery's status page, Prometheus, and a
[relayed agent dashboard](screens-page.md#agent-screens), the roastery agent's, which the proxy shows through the
agent's connection, its tab marked with a signal. `make open` opens it, and the tour's links open in it.

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8494/> | `SPRING_BOOT_DEMO_DASHBOARD_PORT` |
| The roastery's status page | <http://localhost:8490> | `SPRING_BOOT_DEMO_APP_PORT` |
| Proxy dashboard | <http://localhost:8494/dashboard> | `SPRING_BOOT_DEMO_DASHBOARD_PORT` |
| The roastery agent's direct dashboard | <http://localhost:8495/dashboard> | `SPRING_BOOT_DEMO_AGENT_DASHBOARD_PORT` |
| Prometheus | <http://localhost:9490> | `SPRING_BOOT_DEMO_PROMETHEUS_PORT` |
| The roastery's metrics, through the proxy | <http://localhost:8480/roastery_metrics> | `SPRING_BOOT_DEMO_PROXY_PORT` |

Each port is the [Basics Demo](basics-demo.md)'s plus 400, so the demos can run side by side. If a port is already
taken, set its variable from the table for `make up`, for example `SPRING_BOOT_DEMO_APP_PORT=8491 make up`. `make up`
saves it in `docker/.env`, which every later command and docker compose read, so you set it once; delete its line there
to go back to the default. The same file holds the demo's secrets, the repository's test certificates and a token, which
`make up` writes the first time it runs.

Every port binds to `127.0.0.1` only. The direct agent dashboard has no password, so the agent warns at startup, in the
roastery's log, that it listens on all interfaces without a login: the container's, which only `127.0.0.1` reaches.

## What's Running

| Service | Role |
|---|---|
| `roastery` | A Spring Boot app in Java that roasts a batch of beans every two seconds and ships some to the coffee shop every five, counting both in Micrometer meters. The agent runs inside it, started by the Spring Boot starter, and reads them, with the JVM's and Tomcat's, from the app's metrics registry, in-process; Actuator exposes only its health. Its dashboard is on, at port 8495, from the environment. |
| `proxy` | The stock proxy image, which takes its TLS certificate and key, and the agent's token, from environment variables, with none of them in a file. Its dashboard is on. |
| `prometheus` | Scrapes the roastery's path through the proxy every 5s, and the proxy's own metrics. |

## Where the Agent Is Configured

The roastery has no code for its agent. Its pom depends on the [Spring Boot starter](spring-boot-starter.md),
`com.pambrose:prometheus-proxy-spring-boot-starter`, which runs the agent with the app, and its
[`application.yml`](https://github.com/pambrose/prometheus-proxy/blob/master/demos/spring-boot/app/src/main/resources/application.yml)
sets the agent's properties from the environment the coffee shop's agent reads:

```yaml
--8<-- "demos/spring-boot/app/src/main/resources/application.yml:agent-settings"
```

The starter does the rest, as [Configuring](spring-boot-starter.md#configuring) describes, and the demo's scenarios
show each part:

- The agent is named `roastery-1.0`, after `spring.application.name` and the version in the app's build info, and
  serves the app's metrics at the proxy's `/roastery_metrics`. `./demo.sh settings` shows the settings it started
  with, the token and the certificate only as set.
- It reads the roastery's meters from the app's `PrometheusRegistry` bean, so Actuator exposes only health, its
  default, and there's no `/actuator/prometheus`, password, or Spring Security to set up. `./demo.sh peek` shows it.
- It's the `prometheusAgent` component of `/actuator/health`, UP while it's connected and UNKNOWN, not DOWN, while
  it isn't, so a lost proxy leaves the roastery's health UP. `./demo.sh health` shows it.

[Without the Starter](spring-boot-starter.md#without-the-starter) shows how to wire the agent into an app yourself
instead.

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to where this page covers it.

| Part | What it shows | Why it matters |
|---|---|---|
| 1. A Spring Boot app with the agent embedded | The starter runs the agent from properties in `application.yml`, and logs its secrets only as set | Embedding the agent takes configuration, not code |
| 2. The app's metrics, read in-process, through the proxy | No `/actuator/prometheus`: the agent reads the app's registry, and Prometheus scrapes it through the proxy | There's no metrics endpoint to secure |
| 3. [What Spring Boot's dependency management picked](#spring-boots-versions-of-the-agents-libraries) | The versions of the agent's libraries Spring Boot picked, against the agent's, and how to pin one | You can see what the agent runs with in your app, and fix a conflict |
| 4. [The proxy goes away, and the roastery stays healthy](#the-agents-dashboard) | With the proxy gone, Actuator reports the agent UNKNOWN and the app UP | A proxy outage never takes the app out of service |
| 5. [A graceful shutdown takes the agent down first](#a-graceful-shutdown) | On SIGTERM, the agent stops before Tomcat's graceful shutdown begins | No scrape lands on a half-stopped app during a deploy |

## Scenarios

The scenarios are the tour's parts 3 to 5, in order; [Where the Agent Is Configured](#where-the-agent-is-configured),
above, covers parts 1 and 2. `./demo.sh proxy-start` and `start-app` undo the last two.

### Spring Boot's Versions of the Agent's Libraries

Spring Boot's dependency management, which an app takes from `spring-boot-starter-parent`, sets the version of every
library it knows, whatever version a dependency asks for. Some of the agent's libraries are among them, and the
roastery runs some of those older than the agent is built with. `./demo.sh versions` prints both, from the jars the
running roastery holds and the project's version catalog, and marks each of the roastery's older, the same, or newer.

The agent runs with Spring Boot's versions, as the roastery shows. On every merge, the project builds the
roastery and runs its
[`RoasteryAgentTest`](https://github.com/pambrose/prometheus-proxy/blob/master/demos/spring-boot/app/src/test/java/roastery/RoasteryAgentTest.java),
which starts the agent against a proxy and scrapes through it, so a Spring Boot release that breaks the agent fails
there. Were one to break it, the app's pom sets that library to the agent's version with the property Spring Boot names
it by, such as `prometheus-client.version`, `grpc-java.version`, or `netty.version`, which Spring Boot's
[Version Properties](https://docs.spring.io/spring-boot/appendix/dependency-versions/properties.html) lists for every
library it manages. An app on Spring Boot 4.0 or 4.1 sets two of them, and one on 4.0.7 or earlier a third, as
[Adding the Dependency](spring-boot-starter.md#adding-the-dependency) on the starter's page says. netty-tcnative has
none, since Netty's BOM sets it: the pom would pin `netty-tcnative-classes` and `netty-tcnative-boringssl-static`, with
each native's classifier, in its `dependencyManagement`.

### The Agent's Dashboard

The agent has a [dashboard](agent-dashboard.md) inside the roastery, which the screens page shows as a
relayed agent dashboard, in a tab named after the agent: <http://localhost:8494/screens#roastery-1-0>

That tab needs nothing from the roastery. The agent also serves the dashboard as a direct agent dashboard, on a separate
port, which the demo's compose file turns on with an environment variable, which Spring Boot binds to the starter's
`prometheus-proxy.agent.dashboard.port`, so `application.yml` needn't change:

```yaml
services:
  roastery:
    environment:
      PROMETHEUSPROXY_AGENT_DASHBOARD_PORT: "8495"
```

It has no password here, so the agent warns at startup, in the roastery's log, that it listens on all interfaces
without a login; the demo publishes its port on `127.0.0.1` only.

Its views are every agent's, which the [Ktor Demo](ktor-demo.md#the-agents-own-dashboard) walks through: each path's
recent scrapes and Scrape now, its connection, its settings, and its activity.
[Direct and Relayed Agent Dashboards](agent-dashboard.md#direct-and-relayed-agent-dashboards) says when you'd want
each.

A platform takes an app out of service, or restarts it, when its health check fails, so a proxy outage mustn't fail the
roastery's. `./demo.sh proxy-stop` stops the proxy, and the proxy's dashboard and screens page with it, the relayed
agent dashboard included, but the direct agent dashboard still answers at its address,
<http://localhost:8495/dashboard/connection>, and its Connection view turns failing, with the error the agent got
connecting to the proxy. `./demo.sh health` then shows the agent's component UNKNOWN, not DOWN, and the roastery's
health UP, so a platform that checks it keeps the roastery in service. `./demo.sh proxy-start` brings the proxy back:
the agent connects within a few seconds and registers its path again, and its component is UP again.

### A Graceful Shutdown

`./demo.sh stop-app` stops the roastery with SIGTERM, as a platform does on a deploy or a scale-down. The agent, in the
last lifecycle phase, stops first: it disconnects from the proxy, which drops the roastery's path and stops sending
scrapes before Spring Boot starts shutting down the rest of the app, so no scrape reaches an app that's going away. The
roastery's log shows the order:

``` { .text .pp-output title="The roastery's log" }
Stopping the Prometheus agent roastery-1.0
Commencing graceful shutdown. Waiting for active requests to complete
Graceful shutdown complete
```

With the proxy dashboard beside the agent's, the agent leaves the Agents view as its tab turns red:
<http://localhost:8494/screens#proxy+roastery-1-0>

<figure markdown="span">
  ![roastery-1.0's recent scrapes on the proxy's dashboard beside the same scrapes on the agent's relayed dashboard, before the roastery stops](images/spring-boot-demo/screens.webp#only-dark){ loading=lazy }
  ![roastery-1.0's recent scrapes on the proxy's dashboard beside the same scrapes on the agent's relayed dashboard, before the roastery stops](images/spring-boot-demo/screens-light.webp#only-light){ loading=lazy }
  <figcaption>The proxy's screens page: the roastery's scrapes on the proxy's dashboard and on its agent's, before the roastery stops</figcaption>
</figure>

`./demo.sh start-app` starts it again, and the agent registers its path once more.

The [Plain Kotlin Demo](plain-kotlin-demo.md)'s ovens stop the other way round: each finishes the order it's baking,
then stops its agent. A worker with no web server has no requests to drain, and nothing a scrape could find half shut
down, so its agent serves the oven's metrics until its work is done.

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh settings` | Shows the agent's settings as Spring Boot bound them, and the agent starting | The roastery's log lines from the starter's `PrometheusProxyAgent` and the agent |
| `demo.sh peek` | Tries `/actuator/prometheus`, which the roastery doesn't expose, then reads its metrics through the proxy | `curl` of the app's `/actuator/prometheus`, then of the proxy's `/roastery_metrics` |
| `demo.sh health` | Shows the agent in Actuator's `/actuator/health`: connected, and to which proxy | `curl` of the app's `/actuator/health`, whose `prometheusAgent` component the starter reports from `EmbeddedAgentInfo.isConnected` |
| `demo.sh versions` | Compares the versions of the agent's libraries in the roastery with the agent's | The jar names in the image's `/app/lib`, against `gradle/libs.versions.toml` |
| `demo.sh proxy-stop` / `proxy-start` | Stops the proxy, or starts it again, which the direct agent dashboard shows | `docker compose stop` / `start proxy`: the agent retries every few seconds, its dashboard's Connection view shows the error, and its Activity view the disconnect and the reconnect |
| `demo.sh stop-app` / `start-app` | Stops the roastery with SIGTERM, or starts it again | `docker compose stop` / `start roastery`: Spring Boot stops the agent first, then shuts down the web server |
| `make tour [PART=n]` | Walks through the guided tour, from part 1 or the one given, pausing before each step |  |
| `make status` | The containers, the roastery's state, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the proxy's screens page, which holds the roastery, the proxy's dashboard, the relayed agent dashboard, and Prometheus's graph of the batches roasted, in the browser |  |

## Next Steps { #going-further }

- The demo's [README](https://github.com/pambrose/prometheus-proxy/tree/master/demos/spring-boot) has its guided tour
  and lists the files that set it up. The roastery's code is in `demos/spring-boot/app`.
- [Spring Boot Starter](spring-boot-starter.md) covers the starter the roastery runs its agent with: its properties,
  and changing the agent's settings in code.
- [Embedded Agent](embedded-agent.md) covers the API the starter builds on.
- [Agent Dashboard](agent-dashboard.md) covers the agent's dashboard: its views, and the settings that turn it on.
- [Cloud Platforms](cloud-platforms.md) sets an app with the agent embedded up for real, and
  [Packaging the App](cloud-platforms.md#packaging-the-app) covers its image.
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
    - [Plain Kotlin Demo](plain-kotlin-demo.md): a bakery's ovens, workers with no framework or HTTP server, each
      reading its metrics in-process
    - [Go Demo](go-demo.md): three food trucks, Go programs whose only way out is an HTTP proxy, each with the agent in
      a few lines of its `main`
    - [Rust Demo](rust-demo.md): three vending machines, Rust programs in other people's buildings, which prove who
      they are and move to a standby proxy by themselves

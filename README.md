# <img src="website/prometheus-proxy/docs/images/logo.svg" alt="" width="48" height="48" align="top"> Prometheus Proxy

[![GitHub release (latest by date)](https://img.shields.io/github/v/release/pambrose/prometheus-proxy)](https://github.com/pambrose/prometheus-proxy/releases)
[![Maven Central](https://img.shields.io/maven-central/v/com.pambrose/prometheus-proxy)](https://central.sonatype.com/artifact/com.pambrose/prometheus-proxy)
[![Kotlin version](https://img.shields.io/badge/dynamic/toml?url=https%3A%2F%2Fraw.githubusercontent.com%2Fpambrose%2Fprometheus-proxy%2Fmaster%2Fgradle%2Flibs.versions.toml&query=%24.versions.kotlin&label=kotlin&color=red&logo=kotlin)](https://kotlinlang.org)
[![Java version](https://img.shields.io/badge/dynamic/toml?url=https%3A%2F%2Fraw.githubusercontent.com%2Fpambrose%2Fprometheus-proxy%2Fmaster%2Fgradle%2Flibs.versions.toml&query=%24.versions.jvm&label=java&suffix=%2B&color=orange&logo=openjdk)](https://adoptium.net)
[![CI](https://github.com/pambrose/prometheus-proxy/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/pambrose/prometheus-proxy/actions/workflows/ci.yml)
[![codecov](https://codecov.io/gh/pambrose/prometheus-proxy/branch/master/graph/badge.svg)](https://codecov.io/gh/pambrose/prometheus-proxy)
[![Codacy Badge](https://app.codacy.com/project/badge/Grade/422df508473443df9fbd8ea00fdee973)](https://app.codacy.com/gh/pambrose/prometheus-proxy/dashboard)
[![CodeScene Average Code Health](https://codescene.io/projects/85750/status-badges/average-code-health)](https://codescene.io/projects/85750)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)

[![prometheus-agent Stats](https://dockerhub-readme-stats.vercel.app/api?image=pambrose/prometheus-agent&label=Docker%20Stats&hide=stars)](https://hub.docker.com/r/pambrose/prometheus-agent)
[![prometheus-proxy Stats](https://dockerhub-readme-stats.vercel.app/api?image=pambrose/prometheus-proxy&label=Docker%20Stats&hide=stars)](https://hub.docker.com/r/pambrose/prometheus-proxy)

[Prometheus](https://prometheus.io) is an excellent systems monitoring and alerting toolkit, which uses a pull model for
collecting metrics. The pull model is problematic when a firewall separates a Prometheus server and its metrics
endpoints.

[Prometheus Proxy](https://prometheus-proxy.com/) enables Prometheus to scrape metrics endpoints running
behind a firewall and preserves the native pull-based model architecture.

**See it work on your laptop:** seven self-contained [demos](#-try-the-demos) run the proxy, its agents, and
Prometheus, with Grafana in four of them, with one command, and a guided tour walks you through each one.

## Table of Contents

- [Try the Demos](#-try-the-demos)
- [New Features](#-new-features)
- [Architecture](#-architecture)
- [Quick Start](#-quick-start)
- [Embedding the Agent](#-embedding-the-agent)
- [Documentation](#-documentation)
- [Building with a Coding Agent](#-building-with-a-coding-agent)
- [Security](#-security)
- [Building from Source](#-building-from-source)
- [License](#-license)

## 🎬 Try the Demos

The quickest way to understand Prometheus Proxy is to watch it work. The repository ships seven self-contained demos,
each started with `make up` and run locally. Each has a guided tour, `make tour`, that walks you through
it one step at a time: what to open, what to look for, and how each step does what it does.

<a href="website/prometheus-proxy/docs/images/demo/layout-agents-light.webp#gh-light-mode-only"><img alt="The proxy dashboard in the basics demo: its three agents, and agent-east's registered paths and recent scrapes" src="website/prometheus-proxy/docs/images/demo/layout-agents-light.webp"></a>
<a href="website/prometheus-proxy/docs/images/demo/layout-agents.webp#gh-dark-mode-only"><img alt="The proxy dashboard in the basics demo: its three agents, and agent-east's registered paths and recent scrapes" src="website/prometheus-proxy/docs/images/demo/layout-agents.webp"></a>

| Demo | What you'll see | Tour |
|---|---|---|
| [Basics](demos/basics) | The proxy, its live dashboard, and three agents behind a simulated firewall, with Prometheus and Grafana. A service fails and another hangs, a redundant pair of agents keeps a path up, new targets appear without a restart, a frozen agent is evicted, the proxy refuses a path an agent's identity doesn't allow, an agent's dashboard shows the refusal and a lost proxy from its side, and the dashboard asks for a login. | 11 parts, about 28 minutes     |
| [Network](demos/network) | The same proxy and agents with a simulated WAN between them, and a standby proxy. A far link, a thin one fixed by filtering at the agent, a proxy that goes away, a link that dies silently, a flaky link traced in Zipkin, and the whole WAN going down, each also seen from the agent's direct dashboard. | 7 parts, about 24 minutes |
| [nginx](demos/nginx) | The same proxy and agents behind nginx, which ends the agents' TLS. An agent from before the stream keepalives is cut off every minute by nginx's timeouts, a reload of nginx never reaches an agent that's connected until `worker_shutdown_timeout` is set, a load balancer's shorter timeout calls for a shorter keepalive, and the dashboard's live updates need nginx to pass its WebSocket on. | 4 parts, about 21 minutes |
| [Kubernetes](demos/kubernetes) | The project's Helm charts on two kind clusters. The target cluster exposes nothing, annotating a Service is all it takes for Prometheus to scrape it, Kubernetes replaces a lost agent by itself, a config change costs a restart where a target change doesn't, and mutual TLS refuses an agent without a certificate, with the agent's direct dashboard reached through `kubectl port-forward`. Needs kind, `kubectl`, and Helm as well as Docker. | 6 parts, about 17 minutes |
| [Ktor](demos/ktor) | A Ktor coffee shop with the agent embedded in it, its metrics in Grafana with no port opened for them. A rush fires an alert, a deploy hands the agent's paths to the new version, the shop keeps serving while the proxy is away, the agent's direct dashboard runs inside the app, and every secret comes from the environment. | 7 parts, about 20 minutes |
| [Spring Boot](demos/spring-boot) | A Spring Boot roastery, written in Java, with the agent embedded by the project's Spring Boot starter. The agent starts and stops with the app, reports its connection in Actuator's health, reads the app's metrics in-process, with no `/actuator/prometheus`, runs with the versions of its libraries Spring Boot picks, serves its direct dashboard from inside the app, and goes first in a graceful shutdown. | 5 parts, about 10 minutes |
| [Plain Kotlin](demos/plain-kotlin) | A bakery whose ovens are plain Kotlin programs, with no framework or HTTP server, each with the agent embedded in a few lines of its `main`. An oven listens on no port and is scraped through the proxy all the same, a rush builds a backlog that two more ovens clear, each a separate Prometheus target through the proxy's service discovery with no config change, a scale-in stops ovens cleanly, and ovens with no proxy, a bad certificate, or a wrong token bake all the same. | 5 parts, about 12 minutes |

Start with the basics demo. The proxy and agent are the released images, from Docker Hub, so there's nothing to build:
on macOS or Linux, the basics, network, nginx, Ktor, Spring Boot, and plain Kotlin demos need only
[Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, `make`, `curl`, and a browser; the
Ktor, Spring Boot, and plain Kotlin demos build their apps inside Docker. The Kubernetes demo runs two Kubernetes clusters in Docker, so it also
needs [kind](https://kind.sigs.k8s.io/) 0.33.0 or later, [`kubectl`](https://kubernetes.io/docs/tasks/tools/), and
[Helm](https://helm.sh/) 3 or 4. From the repository's root, `make demos-up` (or `make demos-up-local`, to build them
from the checkout) starts every demo, one after another, and `make demos-down` stops them all; together they take a lot
of memory and CPU.

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.9.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/basics
make up      # pulls the images, starts everything, and prints the screens page's URL
make tour    # the guided tour
make down    # stops the demo and removes its containers
```

The demos use different ports, so they can run side by side. Each demo's README lists what it needs and has its full
script, and the website's
[Basics Demo](https://prometheus-proxy.com/basics-demo/),
[Network Demo](https://prometheus-proxy.com/network-demo/),
[nginx Demo](https://prometheus-proxy.com/nginx-demo/),
[Kubernetes Demo](https://prometheus-proxy.com/kubernetes-demo/),
[Ktor Demo](https://prometheus-proxy.com/ktor-demo/),
[Spring Boot Demo](https://prometheus-proxy.com/spring-boot-demo/), and
[Plain Kotlin Demo](https://prometheus-proxy.com/plain-kotlin-demo/) pages walk through the same
scenarios.

## ✨ New Features

Version 4.9.0 adds:

- **A skill for coding assistants** - `/plugin install prometheus-proxy --marketplace pambrose/prometheus-proxy` gives
  Claude Code a skill that embeds the agent in a JVM, Ktor, or Spring Boot app, configures the proxy and its agents,
  writes Prometheus's scrape config, and finds why a scrape fails; other assistants that read Agent Skills can use it
  too
- **Docs for LLMs** - each docs page is served as Markdown, with `index.md` added to its URL, `llms.txt` links them
  all, and the [Using a Coding Agent](https://prometheus-proxy.com/coding-agents/) page gathers what a coding agent
  needs to build with the project
- **Misspelled settings flagged** - at startup, the agent and the proxy log a WARN for each key of their config section
  that isn't a setting, naming the nearest one, whether it came from a config file, a `-D` setting, or an embedded
  agent's code; the config still loads
- **Certificate expiry** - `proxy_tls_cert_expiry_timestamp_seconds` and `agent_tls_cert_expiry_timestamp_seconds`
  report when the certificates the proxy and the agents were given expire, and new alerts warn 14 days ahead
- **Limit headroom** - the proxy reports how many paths and agents each identity holds, and the busiest agent's paths,
  beside each `proxy.internal` limit, and new alerts warn past 80%, before the proxy refuses anything
- **Unserved paths** - `agent_paths_waiting` counts an agent's paths that aren't registered, taken over by another
  agent or retrying, and `AgentPathsWaiting` warns once one has waited 10 minutes; more metrics cover takeovers,
  discovery, the dashboard relay, stuck in-process sources, agents' connection lifetimes, and consolidated paths
- **Linked Grafana dashboards** - the proxy's and the agents' dashboards link to each other and to any dashboard
  tagged `prometheus-proxy`, show the new metrics, and name themselves at the top, in kiosk mode too

The [release notes](RELEASE_NOTES.md) and the [changelog](CHANGELOG.md) have the full list. Read the release notes'
**Before you upgrade** first: a Kotlin app that embeds the agent now needs Kotlin 2.4 or later to compile. Import the
Grafana dashboards again for their new panels.

Version 4.8.0 added:

- **Failure alerts** - for apps that embed the agent, the builder's `onFailure` handler, added in a Ktor `agent { }`
  block or a Spring Boot customizer too, is told why the agent couldn't start, to send it wherever someone will see
  it, such as a chat channel; the app still runs on without the agent
- **A capped stop** - for apps that embed the agent, the builder's `stopTimeout`, and the Ktor plugin's and the Spring
  Boot starter's `stop-timeout`, cap how long the agent's stop holds up the app's shutdown, to fit the window its
  platform gives it, such as Cloud Run's 10 seconds after `SIGTERM`
- **Screens page** - list your screens, the agents' direct dashboards, Prometheus, Grafana, or any page that allows
  framing, in `proxy.dashboard.screens`, and the proxy serves
  [one page that holds them all](https://prometheus-proxy.com/screens-page/), `/screens` on its dashboard's
  port, in One, Split, or All layouts
- **Agent screens** - with `proxy.dashboard.agentScreens = true`, the screens page gets a tab for each connected agent,
  showing its [relayed agent dashboard](https://prometheus-proxy.com/screens-page/#agent-screens), which the proxy
  shows over the agent's gRPC connection, so the agent opens no port for it; an agent opts out with
  `agent.dashboard.showOnProxy = false`
- **Framing again** - any page, such as a portal, can show the proxy's dashboard and the agents' direct dashboards in a
  frame; `framingEnabled = false` refuses framing, as every dashboard did in 4.7.0

Upgrading from 4.7.0 or earlier, read 4.8.0's **Before you upgrade** in the release notes first: 4.8.0 lets any site
frame the dashboards unless you refuse it, and stops at startup on a few settings 4.7.0 started with, such as an agent
path of more than one segment.

Each earlier release's summary is in the [release notes](RELEASE_NOTES.md), and the [changelog](CHANGELOG.md) has
every change.

## 🧱 Architecture

Prometheus Proxy has two parts:

* `proxy`: runs outside the firewall, next to Prometheus. Prometheus scrapes it on its HTTP port (8080), and agents
  connect to it on its gRPC port (50051).
* `agent`: runs inside the firewall, next to the services it monitors, as a standalone server or embedded in a JVM
  app. It dials out to the proxy, registers the paths it serves, and, when Prometheus scrapes a path on the proxy,
  fetches the path's `/metrics` endpoint or, embedded, reads the app's metrics registry in-process, so the app needs no
  `/metrics` endpoint.

The agent holds one persistent connection, opened from inside the firewall, so nothing outside reaches in. One proxy
works with one or many agents.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/prometheus-proxy-dark.png">
  <img alt="Architecture diagram: Prometheus scrapes the proxy outside the firewall at proxy:8080/app1_metrics and the other paths; the agent inside the firewall holds a one-way persistent connection out to the proxy and fetches app1, app2, and app3's :9100/metrics" src="docs/prometheus-proxy-light.png">
</picture>

The docs site's [Architecture](https://prometheus-proxy.com/architecture/) page has the request flow in full, and its
[Glossary](https://prometheus-proxy.com/glossary/) the terms the docs use.

### Why Prometheus Proxy

- ✅ **No inbound ports** - The agent dials out to the proxy, and nothing outside can reach in. It works across a
  corporate firewall, between clouds or VPCs, and out of a Kubernetes cluster
- ✅ **Prometheus still pulls** - Prometheus scrapes the proxy like any other target, on its own intervals and
  timeouts: no push gateway, no VPN. You point a scrape job at the proxy, and an inner Prometheus's `/federate` can be
  scraped the same way
- ✅ **One proxy for every team** - One proxy serves many agents, each with many paths. Per-agent identities limit each
  team to its paths, with optional TLS and mutual auth, and a live dashboard shows whose agent serves what
- ✅ **Targets change without restarts** - Agents reread a watched file, so a generated target list for a changing
  fleet takes effect at runtime
- ✅ **Built for the WAN link** - Agents drop unwanted metric families before they cross it. They also fail over across
  an ordered list of proxies, and go back to a recovered primary when they next reconnect
- ✅ **Inside your app, if you want** - The agent can run inside a JVM app, by hand or through the Ktor plugin or the
  Spring Boot starter. It reads the app's metrics registry in-process, so the app needs no `/metrics` endpoint, and
  takes its settings in code, so an app on a cloud platform needs no secret files


## 🚀 Quick Start

> 🎬 **Rather watch it first?** The [demos](#-try-the-demos) start the proxy, agents, and Prometheus, with Grafana in four of them, with one command.
>
> 🤖 **Using a coding agent?** Install the project's skill, so it embeds the agent and writes configs that work: see [Building with a Coding Agent](#-building-with-a-coding-agent).

The proxy and the agent run on Java 17 or later, or in Docker. The docs site's
[Quick Start](https://prometheus-proxy.com/getting-started/) walks through each way in more detail, including keeping
them running in the background, and [Running in Production](https://prometheus-proxy.com/production/) adds TLS, agent
authentication, and running them as services.

### With the JARs

1. Download `prometheus-proxy.jar` and `prometheus-agent.jar` from the
   [latest release](https://github.com/pambrose/prometheus-proxy/releases/latest).

2. Start the **proxy**, outside the firewall, next to Prometheus:
   ```bash
   java -jar prometheus-proxy.jar
   ```

3. Start the **agent**, inside the firewall, next to your services, naming the proxy and a config that lists the
   paths the agent serves:
   ```bash
   java -jar prometheus-agent.jar \
     --proxy mymachine.local \
     --config https://raw.githubusercontent.com/pambrose/prometheus-proxy/4.9.0/examples/myapps.conf
   ```

4. Point Prometheus at the proxy, one scrape job per path, as [How Paths Work](#how-paths-work) shows, and check a
   path with:
   ```bash
   curl -s http://mymachine.local:8080/app1_metrics | head
   ```

### With Homebrew

On macOS and Linux, each formula installs the Java it runs on (`openjdk@25`), so there is no JAR to download:

```bash
# On the proxy's machine, outside the firewall
brew install pambrose/tap/prometheus-proxy
prometheus-proxy

# On the agent's machine, inside the firewall
brew install pambrose/tap/prometheus-agent
prometheus-agent --proxy mymachine.local \
  --config https://raw.githubusercontent.com/pambrose/prometheus-proxy/4.9.0/examples/myapps.conf
```

`brew services start prometheus-proxy` keeps one running, and starts it again at every login, with its config in
`$(brew --prefix)/etc/`.

### With Docker

```bash
# Create a network for the two containers
docker network create prometheus-proxy-net

# Start proxy, with its metrics enabled, publishing only its scrape port, on this host's loopback
docker run --rm --name prometheus-proxy --network prometheus-proxy-net \
  -p 127.0.0.1:8080:8080 \
  --env METRICS_ENABLED=true \
  pambrose/prometheus-proxy:4.9.0

# Start agent, in another terminal
docker run --rm --network prometheus-proxy-net \
  --env PROXY_HOSTNAME=prometheus-proxy \
  --env AGENT_CONFIG='https://raw.githubusercontent.com/pambrose/prometheus-proxy/4.9.0/examples/simple.conf' \
  pambrose/prometheus-agent:4.9.0

# Scrape the proxy's and the agent's own metrics through the proxy
curl http://localhost:8080/proxy_metrics
curl http://localhost:8080/agent_metrics
```

The agent reaches the proxy by its container name on the network they share, and its config,
[simple.conf](examples/simple.conf), fetches the proxy's metrics too, which is why the proxy sets `METRICS_ENABLED`.
In a real deployment the agent runs on another host, and the proxy publishes the agents' port, 50051, and requires TLS
and a token, as the docs site's [Production Setup](https://prometheus-proxy.com/docker/#production-setup) shows. The
images run on amd64, arm64, s390x, and ppc64le.

### How Paths Work

An agent's config lists the paths it serves, each with the URL the agent fetches for it. With the proxy on
*mymachine.local*, [myapps.conf](examples/myapps.conf) holds:

```hocon
agent {
  pathConfigs: [
    {
      name: "App1 metrics"
      path: app1_metrics
      labels: "{\"key1\": \"value1\", \"key2\": \"2\"}"
      url: "http://app1.local:9100/metrics"
    },
    {
      name: "App2 metrics"
      path: app2_metrics
      labels: "{\"key3\": \"value3\", \"key4\": \"4\"}"
      url: "http://app2.local:9100/metrics"
    },
    {
      name: "App3 metrics"
      path: app3_metrics
      labels: "{\"key5\": \"value5\", \"key6\": \"6\"}"
      url: "http://app3.local:9100/metrics"
    }
  ]
}
```

Prometheus then scrapes `http://mymachine.local:8080/app1_metrics` and the other two, one job per path:

```yaml
scrape_configs:
  - job_name: 'app1 metrics'
    metrics_path: '/app1_metrics'
    static_configs:
      - targets: [ 'mymachine.local:8080' ]
```

A job's `basic_auth` or `bearer_token` reaches the target: the proxy passes the `Authorization` header to the agent,
which sends it in place of any credentials in the target's URL, so put TLS between them, as
[Auth Header Forwarding](https://prometheus-proxy.com/security/#auth-header-forwarding) explains. Rather than a job per
path, Prometheus can find the paths itself through the proxy's
[service discovery](https://prometheus-proxy.com/service-discovery/). The [examples](examples) directory holds a
config for each common setup, which the [Example Configs](https://prometheus-proxy.com/examples/) page describes.

## 🧩 Embedding the Agent

An app on the JVM can run the agent inside itself, with no agent process to deploy, and serve its metrics to the
proxy in-process, with no metrics port to open. The library is on Maven Central:

```kotlin
// build.gradle.kts
repositories {
  mavenCentral()
}

dependencies {
  implementation("com.pambrose:prometheus-proxy:4.9.0")
}
```

A program with no HTTP server needs a few lines: the builder reads the proxy and its credentials from the environment,
serves a `PrometheusRegistry` and the agent's own metrics in-process, and `startIfConfigured()` leaves the agent off
where there's no proxy:

```kotlin
embeddedAgent {
  name = "worker-$version"
  fromEnvironment() // PROMETHEUS_PROXY, PROMETHEUS_AGENT_TOKEN, PROMETHEUS_PROXY_CERT, PROMETHEUS_PROXY_AUTHORITY
  source(path = "worker_metrics", registry = PrometheusRegistry.defaultRegistry)
  agentMetricsAt(path = "worker_agent_metrics")
}.startIfConfigured().use { worker.run() }
```

A Ktor app installs the agent with the [Ktor plugin](https://prometheus-proxy.com/ktor-plugin/),
`com.pambrose:prometheus-proxy-ktor`, and a Spring Boot app adds the
[Spring Boot starter](https://prometheus-proxy.com/spring-boot-starter/),
`com.pambrose:prometheus-proxy-spring-boot-starter`, each at the same version. The agent runs on Java 17 or later, and
an app written in Kotlin compiles with Kotlin 2.4 or later. The docs site's
[Embedded Agent](https://prometheus-proxy.com/embedded-agent/) page covers the rest, from Java and settings in code to
stopping the agent with the app, and the [Ktor](demos/ktor), [Spring Boot](demos/spring-boot), and
[Plain Kotlin](demos/plain-kotlin) demos each run an app with the agent inside it.

## 📖 Documentation

The [docs site](https://prometheus-proxy.com/) has the full documentation, and serves each page as Markdown too, which
its [llms.txt](https://prometheus-proxy.com/llms.txt) links. Where to find each topic:

**Configure**

- [Configuration](https://prometheus-proxy.com/configuration/): how options, environment variables, `-D` properties,
  and config files in HOCON, JSON, or properties combine
- [Agent Configuration](https://prometheus-proxy.com/configuration/agent/): paths,
  [dynamic target discovery](https://prometheus-proxy.com/configuration/agent/#dynamic-target-discovery) from a watched
  file, [proxy failover](https://prometheus-proxy.com/configuration/agent/#proxy-failover),
  [metric filtering](https://prometheus-proxy.com/configuration/agent/#metric-filtering), and every agent setting
- [Proxy Configuration](https://prometheus-proxy.com/configuration/proxy/): every proxy setting
- [CLI Reference](https://prometheus-proxy.com/cli-reference/): every command-line option and environment variable
- [Security](https://prometheus-proxy.com/security/) and [TLS Setup](https://prometheus-proxy.com/security/tls/): TLS
  and mutual TLS, agent tokens, per-agent identities that limit each agent to its paths, and what each port exposes
- [Prometheus Service Discovery](https://prometheus-proxy.com/service-discovery/): Prometheus finds the proxy's paths
  itself
- [Example Configs](https://prometheus-proxy.com/examples/): the ready-to-run configs in [examples](examples)

**Deploy**

- [Docker](https://prometheus-proxy.com/docker/): the images, compose files, and a production setup
- [Kubernetes](https://prometheus-proxy.com/kubernetes/): the Helm charts in [charts](charts), manifests, sidecar
  agents, and the Prometheus Operator
- [Cloud Platforms](https://prometheus-proxy.com/cloud-platforms/): an app with the agent inside it on ECS, Cloud Run,
  or Azure Container Apps
- [Running in Production](https://prometheus-proxy.com/production/): a pre-flight checklist, running as a service, high
  availability, sizing, and logging
- [Advanced Topics](https://prometheus-proxy.com/advanced/): nginx in front of the proxy, Prometheus federation,
  consolidated paths, gRPC reflection, tuning, and Zipkin tracing

**Operate**

- [Proxy Dashboard](https://prometheus-proxy.com/web-dashboard/): the proxy's live view of its agents, its paths, and
  their recent scrapes
- [Screens Page](https://prometheus-proxy.com/screens-page/): one page that holds the proxy's dashboard, the agents',
  Prometheus, and Grafana
- [Exposing the Proxy Dashboard](https://prometheus-proxy.com/dashboard-exposure/): what to set before others reach it,
  a reverse proxy in front of it, and the settings that keep other sites out
- [Agent Dashboard](https://prometheus-proxy.com/agent-dashboard/): an agent's own view, on its port or relayed through
  the proxy
- [Monitoring](https://prometheus-proxy.com/monitoring/) and [Grafana & Alerting](https://prometheus-proxy.com/grafana/):
  the proxy's and the agents' metrics and admin endpoints, and ready-to-import dashboards and alert rules
- [Onboarding a Team](https://prometheus-proxy.com/onboarding/): a team's identity and paths on a shared proxy
- [Upgrading](https://prometheus-proxy.com/upgrading/): what each release changes, and what a proxy restart interrupts
- [Troubleshooting](https://prometheus-proxy.com/troubleshooting/): common failures, how to confirm each, and the fix

**JVM Embed**

- [Embedded Agent](https://prometheus-proxy.com/embedded-agent/), [Ktor Plugin](https://prometheus-proxy.com/ktor-plugin/),
  and [Spring Boot Starter](https://prometheus-proxy.com/spring-boot-starter/): running the agent in an app
- [Embedded Agent API](https://prometheus-proxy.com/embedded-api/),
  [Debugging an Embedded Agent](https://prometheus-proxy.com/embedded-debugging/), and
  [Upgrading an Embedded Agent](https://prometheus-proxy.com/embedded-upgrading/)
- [KDocs](https://prometheus-proxy.com/kdocs/): the API reference

## 🤖 Building with a Coding Agent

A [skill](plugins/prometheus-proxy/) gives a coding agent what it needs to embed the agent, configure the proxy and
agents, and write Prometheus's scrape config. To install it in Claude Code:

```text
/plugin install prometheus-proxy --marketplace pambrose/prometheus-proxy
```

[Using a Coding Agent](https://prometheus-proxy.com/coding-agents/) covers other coding agents, the docs as Markdown,
and rules to paste into your app's `AGENTS.md`.

## 🔐 Security

The proxy's scrape port has no authentication, and its dashboard, once turned on, none until you set a password, so
keep both on an internal network: anyone who reaches the scrape port can have the agents scrape their targets. Encrypt
the agents' connections with TLS, mutual if you like, and authenticate agents with a token or with per-agent identities
that limit each to its paths. The docs site's [Security](https://prometheus-proxy.com/security/) page covers each, and
[Running in Production](https://prometheus-proxy.com/production/) gathers them in a checklist.

Report a security problem privately, not in a public issue, pull request, or discussion: use GitHub's
[private vulnerability reporting](https://github.com/pambrose/prometheus-proxy/security/advisories/new).
[SECURITY.md](SECURITY.md) lists what a useful report includes and which documented behavior is by design.

## 🧰 Building from Source

```bash
git clone https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy
./gradlew agentJar proxyJar   # build/libs/prometheus-proxy.jar and build/libs/prometheus-agent.jar
```

## 📄 License

This project is licensed under the Apache License 2.0 - see [LICENSE.txt](LICENSE.txt) for details.

## Related Links

* [Prometheus.io](https://prometheus.io)
* [gRPC](https://grpc.io)
* [Typesafe Config](https://github.com/lightbend/config)
* [tscfg](https://github.com/carueda/tscfg), which generates the config classes from the reference config

---
icon: lucide/cog
description: >-
  Run the agent inside a Rust program, so Prometheus scrapes its metrics through the proxy with no metrics port: the
  crate, its settings, the metrics libraries it works with, how it treats the program, and what the JVM agent has that
  it leaves out.
---

# Rust Agent

A Rust program can run the agent in-process, with the crate `prometheus-proxy-agent`. The agent connects out to the
proxy, and answers each scrape by calling a closure that gives the program's metrics, so the program needs no metrics
port.

It's a smaller agent than the JVM's, with the [Go agent](go-agent.md)'s features: it serves the program's metrics,
[leaves out the rest](#what-it-leaves-out), and [does a few things differently](#what-it-does-differently). The crate is
0.x, so its API may still change. [When to Embed](embedded-agent.md#when-to-use) weighs embedding the agent against
running a standalone one beside the program, which works for Rust as for any language.

## You Need a Proxy

The agent connects out to a proxy, which Prometheus scrapes, so start one first. To try it on your machine, run the
Quick Start's [steps 1 and 2](getting-started.md#installation), then come back here;
[Embed](embed/index.md#you-need-a-proxy) gives the other ways. The proxy needs no setting for a Rust agent. An older
proxy works too, without the features its release lacks
([Versions That Work Together](upgrading.md#versions-that-work-together)).

## Adding the Crate

```toml
--8<-- "RustAgent.txt:dependencies"
```

The `prometheus-client` feature serves a registry of that library's 0.26. Leave out both for
[another metrics library](#other-metrics-libraries). The agent needs Rust 1.88 or later, and a tokio runtime, which it
can have [to itself](#without-tokio). The crate's versions are separate from the proxy's releases. Its API reference is
on [docs.rs](https://docs.rs/prometheus-proxy-agent).

### Its TLS and the Program's

The agent's TLS is [rustls](https://docs.rs/rustls), with aws-lc-rs for its cryptography, as rustls has by default.
Cargo builds one rustls for the whole program, so the agent changes nothing for a program on those defaults. A program
on ring, as [kube](https://docs.rs/kube)'s defaults are, needs the agent on it too:

```toml
--8<-- "RustAgent.txt:ring"
```

With both turned on, rustls can't tell which to use. It panics when the program first makes a TLS configuration, with
`Could not automatically determine the process-level CryptoProvider`. `cargo tree -e features -i rustls` shows which
crates turn on each. A program that has to have both chooses one as it starts, with
`rustls::crypto::aws_lc_rs::default_provider().install_default()`, or ring's, and the agent then uses that one.

Either library needs a C compiler to build, and on Alpine, the `musl-dev` package.

## Serving the Program's Metrics

This worker has no HTTP server. The agent serves its metrics at the proxy's `/worker_metrics`:

```rust
--8<-- "rust/examples/docs/worker.rs:worker"
```

- **`from_env` reads the proxy** from `PROMETHEUS_PROXY`, and a token and the proxy's certificate where they're set
  ([Settings from the Environment](#settings-from-the-environment)).
- **`path` adds a path the agent serves** on the proxy, with what answers its scrapes. `Path::registry` answers with a
  registry's metrics, in the format each scrape asks for.
- **`build` checks the settings, and connects to nothing.** Its error names every setting that can't work, such as a
  path the proxy would refuse ([Path Rules](configuration/agent.md#path-rules)).
- **`run` connects, and answers scrapes until the future it's given completes.** This one never does. When the agent
  can't connect, or a connection drops, it tries again every 3 seconds, and never gives up.

[`rust/examples/orders.rs`](https://github.com/pambrose/prometheus-proxy/blob/master/rust/examples/orders.rs) is a
whole program to run, and the [Rust Demo](rust-demo.md) runs three, with two proxies, Prometheus, and Grafana, from one
command.

### See the First Scrape

Start the program with `PROMETHEUS_PROXY=localhost:50051` in its environment, for a proxy on the same machine. The agent
logs when it has connected and registered its paths:

``` { .text .pp-output .pp-output--ok title="The program's log" }
INFO prometheus_proxy_agent::connection: The agent is connected proxy="localhost:50051" agent_id="3446402293664822" paths=1
```

!!! note "No line at all?"

    The agent logs through [`tracing`](https://docs.rs/tracing), so its lines show only in a program with a subscriber,
    such as `tracing-subscriber`'s. With that crate's `env-filter` feature, `fmt::init()` shows only errors until
    `RUST_LOG` says otherwise, so set `RUST_LOG=info`.

Scrape the path through the proxy, as Prometheus will:

```bash
curl -i http://localhost:8080/worker_metrics
```

<span class="pp-status pp-status--ok">HTTP/1.1 200 OK</span>, followed by the program's metrics, means every hop works.
<span class="pp-status pp-status--crit">404 Not Found</span> means no agent has registered the path, so check the
program's log ([When Something Fails](#when-something-fails)).

Then give Prometheus a job for the path, with the proxy's host in place of `localhost` where Prometheus runs elsewhere,
and have it read the job:

```yaml
scrape_configs:
  - job_name: 'worker'
    metrics_path: '/worker_metrics'
    static_configs:
      - targets: ['localhost:8080']
```

!!! success "You're done when Prometheus shows `worker` up"

    After Prometheus's next scrape, its target page (Status → Target health) shows `worker` as up: Prometheus is
    scraping the program, in-process, through the proxy.

### Several Paths

One agent can serve several paths, each with its metrics. A path's labels go to its target in the proxy's
[service discovery](service-discovery.md):

```rust
--8<-- "rust/examples/docs/paths.rs:paths"
```

### Other Metrics Libraries

A path takes any closure that returns the program's metrics, so any library that writes a format Prometheus reads works,
with no feature of the crate. `Metrics::text` is for Prometheus's text format, and `Metrics::new` for one whose content
type you name.

=== "prometheus crate"

    ```rust
    --8<-- "rust/examples/docs/prometheus_crate.rs:prometheus"
    ```

=== "metrics crate"

    ```rust
    --8<-- "rust/examples/docs/metrics_crate.rs:metrics"
    ```

    Add `metrics-exporter-prometheus` with `default-features = false`, which leaves out its HTTP server.

The closure gets the [`Scrape`](https://docs.rs/prometheus-proxy-agent/latest/prometheus_proxy_agent/struct.Scrape.html):
the formats it asks for, its query string, its `Authorization` header, and how long it has left.

### Without tokio { #without-tokio }

A program that doesn't use tokio can give the agent a runtime, on a thread of its own. It needs `tokio` with the `rt`
feature:

```rust
--8<-- "rust/examples/docs/thread.rs:thread"
```

### Running without a Proxy { #running-without-a-proxy }

`build` refuses settings with no proxy. A program that also runs where there's none, as on a developer's machine, can
look for one first. This one logs with the `tracing` crate, as the agent does, so add `tracing = "0.1"` too:

```rust
--8<-- "rust/examples/docs/optional.rs:optional"
```

### Stopping the Agent

The agent stops with the program, and the proxy drops its paths as the connection closes. To have it leave first, once
the work is done, give `run` a future that completes then:

```rust
--8<-- "rust/examples/docs/stop.rs:stop"
```

`run` ends within moments, whatever a closure is doing.

## Settings

`Agent::builder()`, or `Agent::from_env()`, starts the settings. A `proxy` and a `path` are required. The rest have
defaults:

| Method                   | Default                 | What it sets                                                                                                                                                       |
|:-------------------------|:------------------------|:-------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `name`                   | `Unnamed-` and the host | The agent's name, as the proxy's dashboard and logs show it                                                                                                        |
| `proxy`                  |                         | A proxy's agent port, `host:port`, or `host` for port 50051. Call it for each proxy, in order of preference: the agent moves to the next when it can't register with one, and starts from the first when a connection drops |
| `path`                   |                         | A path to serve, a `Path`. Call it for each                                                                                                                        |
| `token`                  |                         | The [token](security/index.md#agent-authentication-pre-shared-token) the agent presents to the proxy. Without TLS, it crosses the network as it is                 |
| `tls`                    | None, plaintext         | How to connect with TLS, a `Tls`                                                                                                                                   |
| `client_certificate`     |                         | The agent's certificate and its key, in PEM, added to the TLS set so far                                                                                           |
| `consolidated`           | `false`                 | Whether other agents that set it too can serve the same paths, in [consolidated mode](advanced.md#consolidated-mode)                                               |
| `scrape_timeout`         | 15 seconds              | The longest a scrape may take. Prometheus's timeout applies when it's shorter, less up to half a second on a consolidated path                                     |
| `max_concurrent_scrapes` | 4                       | How many scrapes run at once                                                                                                                                       |

### Settings from the Environment

`Agent::from_env` returns a builder with what these variables set, for the program to add its paths to. They're the ones
the JVM agent's [`fromEnvironment()`](embedded-agent.md#settings-from-the-environment) reads, with the same meanings:

| Variable                     | Sets                                                                                                                       |
|:-----------------------------|:---------------------------------------------------------------------------------------------------------------------------|
| `PROMETHEUS_PROXY`           | A `proxy` for each address, separated by commas                                                                            |
| `PROMETHEUS_AGENT_TOKEN`     | `token`                                                                                                                    |
| `PROMETHEUS_PROXY_CERT`      | `tls`, trusting this certificate, as PEM, on one line or not, or its base64                                                |
| `PROMETHEUS_PROXY_AUTHORITY` | The name to check the proxy's certificate for, `prometheus-proxy` when unset. Read only with the certificate               |

A variable that's unset, or blank, sets nothing. The agent reads none of the JVM agent's other variables, such as
`PROXY_HOSTNAME` or `AGENT_TOKEN`.

### TLS

With `PROMETHEUS_PROXY_CERT`, the agent trusts that certificate, such as the one
[Securing the Link](cloud-platforms.md#securing-the-link) makes. For a proxy whose certificate a public CA issued, call
`.tls(Tls::new())`, which trusts the system's CAs. For one that requires
[mutual TLS](security/tls.md#tls-with-mutual-authentication), add the agent's certificate:

```rust
--8<-- "rust/examples/docs/tls.rs:mutual-tls"
```

### Through nginx, or an HTTP Proxy

- **A proxy behind [nginx](advanced.md#nginx-reverse-proxy)** has its transport filter off, which a JVM agent has to be
  told. A Rust agent finds out as it connects. The proxy logs the one call it refuses first, and counts it in
  `proxy_agent_connect_refusals_total`.
- **On a network whose only way out is an HTTP proxy,** the agent follows `HTTPS_PROXY` and `NO_PROXY`. The login, the
  port the HTTP proxy has to allow, and what `NO_PROXY` takes are as in
  [Going Out through an HTTP Proxy](configuration/agent.md#going-out-through-an-http-proxy), but the Rust agent has no
  setting that names an HTTP proxy.

## How It Treats the Program

- **A closure may block.** Each scrape calls it on a thread of its own, which has the runtime's context, so it can wait
  for the program's async code with `Handle::current().block_on(…)`.
- **One that fails or panics fails only its scrape,** which the agent logs and answers with a 503. In a program built
  with `panic = "abort"`, a panic ends the program, as any other does.
- **One that hangs holds up only its scrape.** At the timeout, the agent answers with a 408 and leaves the call behind.
  Until that call returns, the path's scrapes get a 503, so calls don't pile up. A closure that takes a while can look at
  `Scrape::is_over` now and then, and return.
- **A body can be up to 10 MiB,** past which the scrape fails with a 413.
- **[Native histograms](configuration/agent.md#native-histograms) reach Prometheus** when it asks for them, as a job
  with `scrape_native_histograms` does, for a path that isn't consolidated. `Path::registry` writes the protobuf they
  need.
- **`Agent::status` tells where the agent stands,** for a health check to show. Take it before `run`, which takes the
  agent. Think twice before failing a liveness check on it: restarting the program doesn't bring back its proxy.

## What It Leaves Out

The Rust agent serves a program's metrics. The [JVM agent](embedded-agent.md), embedded or standalone, does more:

|                                                                                 | JVM agent                                          | Rust agent                        |
|:--------------------------------------------------------------------------------|:---------------------------------------------------|:----------------------------------|
| Metrics it serves                                                               | An app's, in-process, and any URL it can reach     | The program's, in-process         |
| Settings                                                                        | Code, a config file, options, and the environment  | Code, and four variables          |
| [Failover](configuration/agent.md#proxy-failover) across several proxies        | Yes                                                | Yes                               |
| [TLS](security/tls.md), mutual TLS, and tokens                                  | Yes                                                | Yes                               |
| [Consolidated mode](advanced.md#consolidated-mode)                              | Yes                                                | Yes                               |
| Taking back a path [another agent took](glossary.md#takeover), once it's free   | Yes                                                | Yes                               |
| [Native histograms](configuration/agent.md#native-histograms)                   | Yes                                                | Yes                               |
| [Metric filtering](configuration/agent.md#metric-filtering)                     | Yes                                                | No                                |
| [Dynamic target discovery](configuration/agent.md#dynamic-target-discovery)     | Yes                                                | No                                |
| [Its dashboard](agent-dashboard.md), and its tab on the [screens page](screens-page.md) | Yes                                        | No                                |
| [Its own metrics](monitoring.md#agent-metrics), the `agent_*` series            | Yes                                                | No                                |
| [Zipkin tracing](advanced.md#zipkin-tracing)                                    | Yes                                                | No                                |

The proxy's dashboard and metrics show a Rust agent, its paths, and their recent scrapes as they do any agent's.

### What It Does Differently

If you've embedded the JVM agent before, these work another way in Rust:

|                                                         | Embedded JVM agent                                                                                                    | Rust agent                                                                          |
|:--------------------------------------------------------|:----------------------------------------------------------------------------------------------------------------------|:------------------------------------------------------------------------------------|
| Scrapes at once, by default                             | 1, which `agent.http.maxConcurrentClients` sets                                                                       | 4, which `max_concurrent_scrapes` sets                                              |
| What the agent's scrape timeout covers                  | The scrape. Only Prometheus's timeout covers its wait for a turn too                                                  | The scrape, and its wait for a turn                                                 |
| What a path's code sees of a scrape                     | A [`MetricsSource`](embedded-agent.md#metrics-served-in-process) gets the `Accept` header and the `name[]` parameters | A closure gets the whole query string, and the `Accept` and `Authorization` headers |
| The largest body                                        | 10 MiB, which `agent.http.maxContentLengthMBytes` sets                                                                | 10 MiB, which no setting changes                                                    |
| With no proxy set                                       | `startIfConfigured()` leaves the agent off, and `start()` tries one on `localhost`                                    | `build` returns an error ([Running without a Proxy](#running-without-a-proxy))      |
| A proxy behind [nginx](advanced.md#nginx-reverse-proxy) | Needs `agent.transportFilterDisabled` set                                                                             | Finds out as it connects                                                            |
| Naming an HTTP proxy                                    | `agent.proxy.httpProxy`, or `HTTPS_PROXY`                                                                             | `HTTPS_PROXY`                                                                       |
| Stopping it                                             | `shutdown()` waits until it has stopped, for up to 30 seconds or the `stopTimeout` you set                            | Complete the future `run` was given, and `run` ends within moments                  |
| Its log lines                                           | Through SLF4J                                                                                                         | Through `tracing`                                                                   |
| Libraries it brings                                     | gRPC, Netty, and Ktor among them, on the app's classpath                                                              | tonic, hyper, and rustls among them                                                 |

### When Another Agent Takes a Path

Unless they all set `consolidated`, the last agent of an identity to register a path
[takes it over](glossary.md#takeover), as a deploy's new version should. The proxy tells the agent that had it, which
stays connected, logs who took the path, and takes it back once no agent serves it, as when the new version stops. Once
told, it never takes the path from an agent that still serves it, even after it reconnects, or comes back from another
of its proxies. Give the program's metrics [a label for each instance](cloud-platforms.md#a-label-for-each-instance), or
Prometheus counts events twice as the path comes back.

An agent's identity comes from its token, and one of
[another identity](security/index.md#per-agent-identities-and-path-authorization) is refused the path while it's served.
With no tokens, or one they all share, every agent has the same identity.

An older proxy tells the agent less. One from 4.11.0 or earlier doesn't say when a path it refused the agent is free,
and one from 4.6.0 or earlier doesn't tell it of a takeover either
([Versions That Work Together](upgrading.md#versions-that-work-together)).

So only one of a program's replicas is scraped at a path they share. Give each a separate path, such as one with its
host name in it. Or set `consolidated` in all of them, and give each one's series a label that tells them apart
([One instance per path](cloud-platforms.md#what-the-app-platform-must-give-it)). The proxy's
[dashboard](web-dashboard.md) shows each takeover in its Activity view.

## When Something Fails

The agent logs what went wrong at WARN. The same failure within 10 minutes is logged at DEBUG, but for a failed scrape
and a path another agent took, which are always a WARN.

| The log line                                              | What to do                                                                                                                                                                                        |
|:----------------------------------------------------------|:--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `The agent isn't connected to its proxy, and tries again` | Its `error` says why, as the next table has it                                                                                                                                                    |
| `The proxy refused a path`                                | Its `reason` says why, and `retried` whether the agent tries again by itself ([Registration Is Rejected](troubleshooting.md#registration-is-rejected))                                            |
| `Another agent took a path, which this one takes back once it's free` | Its `by` names the agent. Expect it in a deploy, whose new version takes the path. If both agents should be scraped, see [When Another Agent Takes a Path](#when-another-agent-takes-a-path) |
| `A scrape failed`                                         | Its `status`, `reason`, and `cause` say what became of the closure ([Prometheus Scrape Returns an Error](troubleshooting.md#prometheus-scrape-returns-an-error))                                  |

What the `error` of an agent that isn't connected says:

| The `error` has | Cause and fix |
|:--|:--|
| `Connection refused`, or a timeout | The proxy's address is wrong, the proxy is down, or a firewall is in the way |
| `Network is unreachable`, or `Network unreachable` with musl | The machine has no route to an address of the proxy's. For a name with several, this is only the last one the agent tried, often an IPv6 one from a container without IPv6, and the `error` leaves out why the others failed. The proxy's IPv4 address in place of its name shows the real reason |
| `no answer in` | Something takes the connection and then says nothing, such as a load balancer with no proxy behind it |
| `through the HTTP proxy` | What comes after it is why the [HTTP proxy](#through-nginx-or-an-http-proxy) it names gave no tunnel. That one may itself not reach the proxy |
| `connection error`, during `connectAgent` | Most often, the proxy, or a gateway in front of it, expects TLS, and the agent has no [TLS settings](#tls) |
| `invalid peer certificate` | The certificate, or the name it's checked for ([TLS Handshake Failures](troubleshooting.md#tls-handshake-failures)) |
| `Unauthenticated` | The [token](troubleshooting.md#unauthenticated-missing-or-invalid-agent-token) |

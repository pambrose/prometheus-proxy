---
icon: lucide/chevrons-right
description: >-
  Run the agent inside a Go program, so Prometheus scrapes its metrics through the proxy with no metrics port: the
  module, its settings, how it treats the program, and what the JVM agent has that it leaves out.
---

# Go Agent

A Go program can run the agent in-process, with the module `github.com/pambrose/prometheus-proxy/go`. The agent
connects out to the proxy, and answers each scrape by calling the program's metrics handler, so the program needs no
metrics port.

It's a smaller agent than the JVM's: it serves the program's metrics, [leaves out the rest](#what-it-leaves-out), and
[does a few things differently](#what-it-does-differently). The module is v0, so its API may still change.
[When to Embed](embedded-agent.md#when-to-use) weighs embedding the agent against running a standalone one beside the
program, which works for Go as for any language.

## You Need a Proxy

The agent connects out to a proxy, which Prometheus scrapes, so start one first. To try it on your machine, run the
Quick Start's [steps 1 and 2](getting-started.md#installation), then come back here;
[Embed](embed/index.md#you-need-a-proxy) gives the other ways. The proxy needs no setting for a Go agent. An older proxy
works too, without the features its release lacks
([Versions That Work Together](upgrading.md#versions-that-work-together)).

## Adding the Module

```bash
go get github.com/pambrose/prometheus-proxy/go/agent
```

The agent needs Go 1.26 or later, and depends only on gRPC and protobuf. The module's versions are separate from the
proxy's releases. Its API reference is on
[pkg.go.dev](https://pkg.go.dev/github.com/pambrose/prometheus-proxy/go/agent).

## Serving the Program's Metrics

This worker has no HTTP server. The agent serves its metrics at the proxy's `/worker_metrics`:

```go
--8<-- "go/examples/docs/worker.go:worker"
```

- **`ConfigFromEnv` reads the proxy** from `PROMETHEUS_PROXY`, and a token and the proxy's certificate where they're
  set ([Settings from the Environment](#settings-from-the-environment)).
- **`Paths` are what the agent serves,** each a path on the proxy and the handler that answers its scrapes. Any
  `http.Handler` works, so any metrics library does. `promhttp.Handler()` serves the Prometheus client's default
  registry.
- **`New` checks the settings, and connects to nothing.** Its error names every setting that can't work, such as a path
  the proxy would refuse ([Path Rules](configuration/agent.md#path-rules)).
- **`Run` connects, and answers scrapes until its context is done.** When it can't connect, or a connection drops, it
  tries again every 3 seconds, and never gives up.

[`go/examples/orders`](https://github.com/pambrose/prometheus-proxy/tree/master/go/examples/orders) is a whole program
to run, and the [Go Demo](go-demo.md) runs three, with a proxy, Prometheus, and Grafana, from one command.

### See the First Scrape

Start the program with `PROMETHEUS_PROXY=localhost:50051` in its environment, for a proxy on the same machine. The agent
logs when it has connected and registered its paths:

``` { .text .pp-output .pp-output--ok title="The program's log" }
INFO The agent is connected proxy=localhost:50051 agent_id=3446402293664822 paths=1
```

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

One agent can serve several paths, each with its handler. A path's labels go to its target in the proxy's
[service discovery](service-discovery.md):

```go
--8<-- "go/examples/docs/paths.go:paths"
```

### Running without a Proxy { #running-without-a-proxy }

`New` refuses settings with no proxy. A program that also runs where there's none, as on a developer's machine, can look
for one first:

```go
--8<-- "go/examples/docs/optional.go:optional"
```

## Settings

`Proxies` and `Paths` are required. The rest of `Config` has defaults:

| Field                  | Default                 | What it sets                                                                                                                                                       |
|:-----------------------|:------------------------|:-------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `Name`                 | `Unnamed-` and the host | The agent's name, as the proxy's dashboard and logs show it                                                                                                        |
| `Proxies`              |                         | The proxies' agent ports, each `host:port`, or `host` for port 50051, in order of preference. The agent moves to the next when it can't register with one, and starts from the first when a connection drops |
| `Paths`                |                         | The paths to serve, each with its `Path`, `Handler`, and `Labels`                                                                                                  |
| `Token`                |                         | The [token](security/index.md#agent-authentication-pre-shared-token) the agent presents to the proxy. Without TLS, it crosses the network as it is. Printing or logging a `Config` shows only that it's set, unless the `Config` is in an unexported field of what's printed |
| `TLS`                  | `nil`, plaintext        | How to connect with TLS, a `*tls.Config`                                                                                                                           |
| `Consolidated`         | `false`                 | Whether other agents that set it too can serve the same paths, in [consolidated mode](advanced.md#consolidated-mode)                                               |
| `ScrapeTimeout`        | 15 seconds              | The longest a scrape may take. Prometheus's timeout applies when it's shorter, less up to half a second on a consolidated path                                     |
| `MaxConcurrentScrapes` | 4                       | How many scrapes run at once                                                                                                                                       |
| `Logger`               | `slog.Default()`        | Where the agent logs, a `*slog.Logger`                                                                                                                             |

### Settings from the Environment

`ConfigFromEnv` returns a `Config` with what these variables set, for the program to add its paths to. They're the ones
the JVM agent's [`fromEnvironment()`](embedded-agent.md#settings-from-the-environment) reads, with the same meanings:

| Variable                     | Sets                                                                                                                       |
|:-----------------------------|:---------------------------------------------------------------------------------------------------------------------------|
| `PROMETHEUS_PROXY`           | `Proxies`, separated by commas                                                                                             |
| `PROMETHEUS_AGENT_TOKEN`     | `Token`                                                                                                                    |
| `PROMETHEUS_PROXY_CERT`      | `TLS`, trusting this certificate, as PEM, on one line or not, or its base64                                                |
| `PROMETHEUS_PROXY_AUTHORITY` | The name to check the proxy's certificate for, `prometheus-proxy` when unset. Read only with the certificate               |

A variable that's unset, or blank, leaves its field empty. The agent reads none of the JVM agent's other variables, such
as `PROXY_HOSTNAME` or `AGENT_TOKEN`.

### TLS

With `PROMETHEUS_PROXY_CERT`, the agent trusts that certificate, such as the one
[Securing the Link](cloud-platforms.md#securing-the-link) makes. For a proxy whose certificate a public CA issued, set
`config.TLS = &tls.Config{}`, which trusts the system's CAs. For one that requires
[mutual TLS](security/tls.md#tls-with-mutual-authentication), add the agent's certificate:

```go
--8<-- "go/examples/docs/tls.go:mutual-tls"
```

### Through nginx, or an HTTP Proxy

- **A proxy behind [nginx](advanced.md#nginx-reverse-proxy)** has its transport filter off, which a JVM agent has to be
  told. A Go agent finds out as it connects. The proxy logs the one call it refuses first, and counts it in
  `proxy_agent_connect_refusals_total`.
- **On a network whose only way out is an HTTP proxy,** the agent follows `HTTPS_PROXY` and `NO_PROXY`. The login, the
  port the HTTP proxy has to allow, and what `NO_PROXY` takes are as in
  [Going Out through an HTTP Proxy](configuration/agent.md#going-out-through-an-http-proxy), but the Go agent has no
  setting that names an HTTP proxy. The [Go Demo](go-demo.md#an-http-proxy-is-the-only-way-out)'s agents go out through
  Squid.

## How It Treats the Program

- **A handler that panics fails only its scrape.** The agent recovers the panic, logs it with its stack, and answers
  with a 503.
- **An answer cut short fails its scrape** with a 503 too, so Prometheus never takes part of the metrics for all of them.
  That's one whose body isn't as long as its `Content-Length`, or whose handler panics with `http.ErrAbortHandler`, as
  an `httputil.ReverseProxy` does when its target goes away partway through. That panic is logged only as a failed
  scrape.
- **A compressed answer fails its scrape** with a 503, and the agent's log names its `Content-Encoding`. The agent asks
  for none, and gzips what it sends the proxy itself, so don't wrap the handler in one that always compresses.
  `promhttp.Handler()` compresses only when it's asked to.
- **A handler that hangs holds up only its scrape.** At the timeout, the agent answers with a 408 and leaves the handler
  behind, its request's context done. Until that call returns, the path's scrapes get a 503, so calls don't pile up.
- **A handler sees the scrape's request.** It has Prometheus's query string, such as its `name[]` parameters, and its
  `Accept` and `Authorization` headers, so a handler that checks a login goes on working. Its
  `X-Prometheus-Scrape-Timeout-Seconds` header gives the time it has, less any wait for its turn.
- **A body can be up to 10 MiB,** past which the scrape fails with a 413.
- **[Native histograms](configuration/agent.md#native-histograms) reach Prometheus** when it asks for them, as a job
  with `scrape_native_histograms` does, for a path that isn't consolidated.
- **`Connected` and `ProxyEndpoint` tell where the agent stands,** for a health check to show. Think twice before
  failing a liveness check on them: restarting the program doesn't bring back its proxy.
- **To stop the agent, cancel the context `Run` was given.** The proxy drops the agent's paths at once. `Run` returns
  within moments, whatever a handler is doing, so a program can wait for it before it exits, as `orders` does.

## What It Leaves Out

The Go agent serves a program's metrics. The [JVM agent](embedded-agent.md), embedded or standalone, does more:

|                                                                                 | JVM agent                                          | Go agent                          |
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

The proxy's dashboard and metrics show a Go agent, its paths, and their recent scrapes as they do any agent's.

### What It Does Differently

If you've embedded the JVM agent before, these work another way in Go:

|                                                         | Embedded JVM agent                                                                                                    | Go agent                                                                            |
|:--------------------------------------------------------|:----------------------------------------------------------------------------------------------------------------------|:------------------------------------------------------------------------------------|
| Scrapes at once, by default                             | 1, which `agent.http.maxConcurrentClients` sets                                                                       | 4, which `MaxConcurrentScrapes` sets                                                |
| What the agent's scrape timeout covers                  | The scrape. Only Prometheus's timeout covers its wait for a turn too                                                  | The scrape, and its wait for a turn                                                 |
| What a path's code sees of a scrape                     | A [`MetricsSource`](embedded-agent.md#metrics-served-in-process) gets the `Accept` header and the `name[]` parameters | A handler gets the whole query string, and the `Accept` and `Authorization` headers |
| The largest body                                        | 10 MiB, which `agent.http.maxContentLengthMBytes` sets                                                                | 10 MiB, which no setting changes                                                    |
| With no proxy set                                       | `startIfConfigured()` leaves the agent off, and `start()` tries one on `localhost`                                    | `New` returns an error ([Running without a Proxy](#running-without-a-proxy))        |
| A proxy behind [nginx](advanced.md#nginx-reverse-proxy) | Needs `agent.transportFilterDisabled` set                                                                             | Finds out as it connects                                                            |
| Naming an HTTP proxy                                    | `agent.proxy.httpProxy`, or `HTTPS_PROXY`                                                                             | `HTTPS_PROXY`                                                                       |
| Stopping it                                             | `shutdown()` waits until it has stopped, for up to 30 seconds or the `stopTimeout` you set                            | Cancel the context `Run` was given, and `Run` returns within moments                |
| Its log lines                                           | Through SLF4J                                                                                                         | Through `slog`                                                                      |
| Libraries it brings                                     | gRPC, Netty, and Ktor among them, on the app's classpath                                                              | gRPC and protobuf                                                                   |

### When Another Agent Takes a Path

Unless they all set `Consolidated`, the last agent of an identity to register a path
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
host name in it. Or set `Consolidated` in all of them, and give each one's series a label that tells them apart
([One instance per path](cloud-platforms.md#what-the-app-platform-must-give-it)). The proxy's
[dashboard](web-dashboard.md) shows each takeover in its Activity view.

## When Something Fails

The agent logs what went wrong at WARN. The same failure within 10 minutes is logged at DEBUG, but for a failed scrape
and a path another agent took, which are always a WARN.

| The log line                                              | What to do                                                                                                                                                                                        |
|:----------------------------------------------------------|:--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `The agent isn't connected to its proxy, and tries again` | Its `error` says why, as the next table has it                                                                                                                                                    |
| `Ignoring the HTTP proxy in the environment, so the agent connects to its proxy directly` | Its `variable` names a proxy the agent can't use, and its `error` says why. [An HTTP proxy's URL](configuration/agent.md#going-out-through-an-http-proxy) has to be an `http://` one |
| `The proxy refused a path`                                | Its `reason` says why, and `retried` whether the agent tries again by itself ([Registration Is Rejected](troubleshooting.md#registration-is-rejected))                                            |
| `Another agent took a path, which this one takes back once it's free` | Its `by` names the agent. Expect it in a deploy, whose new version takes the path. If both agents should be scraped, see [When Another Agent Takes a Path](#when-another-agent-takes-a-path) |
| `A scrape failed`                                         | Its `status` and `reason` say what became of the handler, and its `cause` has the start of what one that answered with an error wrote, which the proxy isn't told ([Prometheus Scrape Returns an Error](troubleshooting.md#prometheus-scrape-returns-an-error)) |

What the `error` of an agent that isn't connected says:

| The `error` has | Cause and fix |
|:--|:--|
| `connection refused`, or a timeout | The proxy's address is wrong, the proxy is down, or a firewall is in the way |
| `produced zero addresses` | DNS doesn't know the proxy's host name |
| `network is unreachable` | The machine has no route to an address of the proxy's. For a name with several, this is only the last one the agent tried, often an IPv6 one from a container without IPv6, and the `error` leaves out why the others failed. The proxy's IPv4 address in place of its name shows the real reason |
| `error reading server preface` | Most often, the proxy, or a gateway in front of it, expects TLS, and the agent has no [TLS settings](#tls). Otherwise, it's the wrong port |
| `x509` or `tls` | The certificate, or the name it's checked for, which comes last ([TLS Handshake Failures](troubleshooting.md#tls-handshake-failures)) |
| `Unauthenticated` | The [token](troubleshooting.md#unauthenticated-missing-or-invalid-agent-token) |
| `through the HTTP proxy` | What comes after it is why [the HTTP proxy](troubleshooting.md#through-an-http-proxy) gave no tunnel |

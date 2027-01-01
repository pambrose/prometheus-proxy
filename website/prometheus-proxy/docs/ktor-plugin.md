---
icon: lucide/plug
---

# Ktor Plugin

A Ktor app can run the [embedded agent](embedded-agent.md) by installing a plugin, `com.pambrose:prometheus-proxy-ktor`.
The plugin starts the agent with the app, stops it with the app, and serves the app's metrics registry to Prometheus
through the proxy. The agent reads the registry in-process, so the app needs no `/metrics` route, no credentials for
one, and no port for the agent to scrape. It can keep a `/metrics` route for debugging, which the agent doesn't use
([Metrics Served In-Process](embedded-agent.md#metrics-served-in-process)). The [Ktor Demo](ktor-demo.md)'s coffee shop
runs it, under load, with Grafana.

## You Need a Proxy

The agent connects out to a proxy, which Prometheus scrapes, so start one first. To try it on your machine, run the
Quick Start's [steps 1 and 2](getting-started.md#installation), then come back here;
[Embed](embed/index.md#you-need-a-proxy) gives the other ways. The `proxy` key in `application.conf`, or
`proxy(...)` in the `agent { }` block, tells the agent where the proxy is. The examples below read it from
`PROMETHEUS_PROXY`, and leave the agent off without it.

## Adding the Dependency

=== "Gradle (Kotlin DSL)"

    ```kotlin
    --8<-- "EmbeddedAgentExamples.txt:ktor-gradle-dependency"
    ```

=== "Maven"

    ```xml
    --8<-- "EmbeddedAgentExamples.txt:ktor-maven-dependency"
    ```

The plugin needs Ktor 3, Kotlin 2.4 or later, and Java 17 or later. It's released with the agent, at the agent's
version. The agent runs Ktor itself, for its HTTP client and its dashboard, so the app's Ktor must be the agent's
version or later:

- **In Gradle, there's nothing to do.** The agent brings Ktor's BOM, with the plugin or without it, which raises every
  Ktor module the app has to the agent's version, whatever version the app gives them. A later one stays.
- **In Maven, set it yourself.** Maven picks the version nearest the app and ignores a dependency's BOM, so declare the
  Ktor modules, or import `io.ktor:ktor-bom`, at the agent's version or later. The Prometheus Java client's BOM, in the
  tab above, is for an app on Micrometer 1.16 or older.

[An App with the Same Libraries](embedded-agent.md#an-app-with-the-same-libraries) covers the agent's other libraries.

## Installing

Install it with the app's registry and the path Prometheus scrapes it at. Give the agent its proxy, here from the app's
environment with [`fromEnvironment()`](embedded-agent.md#settings-from-the-environment):

```kotlin
--8<-- "ktor-plugin/src/test/kotlin/website/KtorPluginExample.kt:install"
```

With that, the app gets:

- **An agent that starts and stops with the app.** It starts once every module of the app has loaded. It begins
  stopping as soon as the server does, before the server drains the requests in flight: the agent disconnects, the
  proxy drops its paths, and no scrape reaches an app that's going away. The app's shutdown waits for it, up to the
  agent's `stopTimeout`, 30 seconds by default, without taking that time from the server's grace period. In development
  mode, a reload stops the old app's agent and starts the new one's.
- **Its metrics at the proxy's `/my_app_metrics`,** read from the registry for each scrape. The agent writes the format
  Prometheus asks for, within its limits and through the path's filter, as
  [Metrics Served In-Process](embedded-agent.md#metrics-served-in-process) describes. Micrometer's
  `PrometheusMeterRegistry` gives its registry as `prometheusRegistry`; an app on the Prometheus Java client gives its
  own, such as `PrometheusRegistry.defaultRegistry`. A registry needs a path, which has no default, since two apps given
  the same one would take the path from each other. So would an app's replicas: with more than one, give each a separate
  path, or make their agents consolidated ([An App with Several
  Replicas](embedded-agent.md#an-app-with-several-replicas)).
- **An app that runs without an agent that can't start.** Without a proxy, as on a developer's machine or in
  `testApplication`, the agent logs a line and stays off. The proxy can come from the file, the install block, or the
  agent's `PROXY_HOSTNAME`. A setting the agent rejects, such as an unreadable certificate, is logged, and the agent
  stays off without stopping the app. To have the app fail to start instead, also when there's no proxy, set
  `required = true`. To have the app told why, add an `onFailure` handler in the `agent { }` block
  ([below](#a-failed-start-and-the-stop)).

The `agent { }` block takes the agent's [`EmbeddedAgentConfig.Builder`](embedded-api.md#embeddedagentconfig), with a
typed method for each setting, such as a certificate the app reads from a secret store. Its `agentMetricsAt(path)`
serves the [agent's own metrics](embedded-agent.md#the-agents-own-metrics) through the proxy too, with no port, as the
file's `metrics-proxy-path` does.

As with any embedded agent, the agent's environment variables, such as `AGENT_TOKEN` or `PROXY_HOSTNAME`, take
precedence over its settings, and `PROXY_HOSTNAME` alone starts the agent. Give the app's variables other names,
as `fromEnvironment()`'s `PROMETHEUS_` ones are.

## See the First Scrape

Start the app with `PROMETHEUS_PROXY=localhost:50051` in its environment, for a proxy on the same machine. A Ktor app
often listens on 8080, as the proxy's scrape port does, so on one machine, give the app another, such as with
`ktor.deployment.port`. Once the app has started, the agent logs, through the app's
[logging](embedded-debugging.md#logging), when it has connected and registered the path:

``` { .text .pp-output .pp-output--ok title="The app's log" }
Connected to proxy at localhost:50051 using plaintext
Registered in-process as /my_app_metrics with labels {} (static)
```

Without a proxy, the plugin logs
`No proxy is set (prometheus-proxy.agent.proxy or PROXY_HOSTNAME), so the Prometheus agent stays off` instead. Scrape
the path through the proxy, as Prometheus will:

```bash
curl -i http://localhost:8080/my_app_metrics
```

``` { .text .pp-output .pp-output--ok title="curl's output, in part" }
HTTP/1.1 200 OK
Content-Type: text/plain; version=0.0.4; charset=utf-8

# HELP jvm_threads_live_threads The current number of live threads including both daemon and non-daemon threads
# TYPE jvm_threads_live_threads gauge
jvm_threads_live_threads 30.0
```

The body is the app's registry, read in-process: the JVM's metrics, which `MicrometerMetrics` binds, the app's own,
and Ktor's HTTP metrics once the app has served a request. <span class="pp-status pp-status--crit">404 Not Found</span>
means no agent has registered the path. Check the app's log for the `Registered` line;
[Debugging an Embedded Agent](embedded-debugging.md) shows where else to look.

Then give Prometheus a job for the path, with the proxy's host in place of `localhost` where Prometheus runs elsewhere,
and have it read the job:

```yaml
scrape_configs:
  - job_name: 'my-app'
    metrics_path: '/my_app_metrics'
    static_configs:
      - targets: ['localhost:8080']
```

!!! success "You're done when Prometheus shows `my-app` up"

    After Prometheus's next scrape, its target page (Status → Target health) shows `my-app` as up: Prometheus is
    scraping the app's registry, in-process, through the proxy.

## A Failed Start, and the Stop

Since 4.8.0, the `agent { }` block can add a failure handler and set a stop timeout. Both are the builder's settings,
so they go in the block, as for any [embedded agent](embedded-api.md#embeddedagentconfig).

An agent that can't start stays off while the app runs on, and the plugin logs why. To be told too, add a handler in
the block with `onFailure { reason, cause -> }`. It's given the log's reason, which holds no token, password, or PEM,
and what was thrown, so the app can send it where someone will see it, such as a chat channel.

The handlers are also told of a failure before the agent's start, such as a value in the file the plugin can't read,
or an `agent { }` block that throws. The plugin runs every block whatever failed, so each block's handler is added
before they're told. Only an `enabled` or `required` the plugin can't read fails the app's start instead, since those
decide whether the agent starts. The handlers aren't told of a `required` agent's failure, which fails the app's
start, nor of an agent left off on purpose, not `enabled` or without a proxy. A handler that throws is logged, without
failing the app's start.

`stopTimeout` is how long the app's shutdown waits for the agent's stop: 30 seconds, unless the file's `stop-timeout`
or the block sets another. Set it inside the shutdown window the app's platform gives, such as Cloud Run's 10 seconds
after `SIGTERM`. Once it's up, the app stops anyway, with a warning, and the agent goes on stopping on its own. An app
that stops while its agent is still starting stops the agent as soon as it has started.

```kotlin
--8<-- "ktor-plugin/src/test/kotlin/website/KtorPluginExample.kt:on-failure"
```

## Settings in application.conf

An app that reads its settings from a file, through `EngineMain` or `configure()`, can keep the agent's there too. Put
them under `prometheus-proxy.agent`, in HOCON or the same keys in YAML:

```hocon
--8<-- "ktor-plugin/src/test/resources/website/application.conf:conf"
```

The install block is then left with what a file can't hold, the registry:

```kotlin
--8<-- "ktor-plugin/src/test/kotlin/website/KtorPluginExample.kt:install-file"
```

The install block runs after the file is read, so a setting it makes takes precedence. A `settings.<key>` key is the
exception: it takes precedence over the builder's methods, as anything `setting()` sets does, so change one with
`setting()` and its key. An app started with `embeddedServer` reads no file, so it has only the block's settings.

The keys are the [Spring Boot Starter](spring-boot-starter.md)'s properties. A blank value, such as an unset
environment variable gives, counts as unset. A boolean, such as `tls` or `enabled`, takes `true` or `false`, or
`yes`, `on`, `no`, or `off`, as HOCON's do, in any case. A key the plugin doesn't read has no effect, and the plugin
warns about it at startup, naming the nearest key below:

| Key                        | Default                    | What it sets                                                                                                                                                                  |
|----------------------------|----------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `proxy`                    |                            | The proxy, as `host` or `host:port` (the port defaults to 50051), or several, separated by commas, in the order the agent fails over through them. Unset, the agent stays off, unless the install block, a `settings` key, or `PROXY_HOSTNAME` names one |
| `token`                    |                            | The token the agent presents to the proxy, which has to match the proxy's                                                                                                     |
| `tls`                      | `false`                    | Whether the agent connects to the proxy over [TLS](security/tls.md) with no certificate set, trusting the proxy's certificate by the JVM's trust store, as for a public CA's; `trust-certificate` and `client-certificate` turn TLS on without it |
| `trust-certificate`        |                            | The certificate the agent trusts the proxy's by, as PEM text or its base64, which turns [TLS](security/tls.md) on                                                             |
| `authority`                |                            | The name the proxy's certificate was issued to, when it isn't the host the agent connects to; used with `trust-certificate`                                                   |
| `client-certificate`       |                            | The agent's certificate chain, as PEM text or its base64, for a proxy that requires mutual TLS                                                                                |
| `client-key`               |                            | The private key of `client-certificate`, as PEM text or its base64                                                                                                            |
| `name`                     | `Unnamed-` and the host    | The agent's name, as the proxy's dashboard and logs show it                                                                                                                   |
| `path`                     |                            | The proxy's path the registry is served at; required with a registry                                                                                                          |
| `labels.<name>`            |                            | The labels of the registry's path, in the proxy's [service discovery](service-discovery.md)                                                                                   |
| `paths`                    |                            | Other targets the agent scrapes over HTTP, a list, each served at its `path` from its `url`, with `username`, `password`, and `labels`; an entry without a `path` or a `url` fails the agent's start          |
| `consolidated`             | `false`                    | Whether the agent registers its paths in [consolidated mode](advanced.md#consolidated-mode), alongside other agents serving them                                               |
| `metrics-port`             |                            | The port of the agent's own metrics, which are off without one, for a scraper on the app's network ([Port or Proxy Path](monitoring.md#port-or-proxy-path))     |
| `metrics-proxy-path`       |                            | The proxy's path the [agent's own metrics](embedded-agent.md#the-agents-own-metrics) are served at, read in-process, with no port; off without one. They stay apart from the app's path, whose JVM metrics they'd repeat |
| `metrics-proxy-path-labels.<name>` |                   | The labels of `metrics-proxy-path`, in the proxy's [service discovery](service-discovery.md)                                                                                   |
| `dashboard.port`, `.host`  |                            | The agent's direct [dashboard](agent-dashboard.md), off without a port, listening on every interface unless `host` names one, such as `127.0.0.1`                             |
| `dashboard.password`       |                            | Requires a login to the direct dashboard, as `dashboard.username` (`admin` by default)                                                                                        |
| `required`                 | `false`                    | Whether the app fails to start when the agent can't, or has no proxy                                                                                                          |
| `stop-timeout`             | `30s`                      | Since 4.8.0, the agent's `stopTimeout`: how long the app's shutdown waits for its stop, more than zero, as a number of seconds or a duration such as `10s` or `PT10S`                      |
| `settings.<key>`           |                            | Any other [agent setting](configuration/agent.md), by its key under `agent`, such as `settings.scrapeTimeoutSecs = 20`. It takes precedence over the keys above              |
| `enabled`                  | `true`                     | Whether to run the agent at all                                                                                                                                               |

Spell a `settings` key as the agent does, `settings.proxy.httpProxy`, not `settings.proxy.http-proxy`: another spelling
has no effect, and the agent's warning names the nearest setting.

`enabled`, `required`, `path`, and `labels` are the install block's properties too; the rest are the builder's. An
`agent { }` block sets only the builder's: the plugin has read the install block's by the time the block runs, so
setting `path` or `registry` there, which would do nothing, doesn't compile. To read one of the install block's in it,
name its receiver, as `this@install.required`.

A proxy with agent screens on shows the agent's relayed dashboard on its screens page, whether or not `dashboard.port`
turns its direct dashboard on. The proxy reaches it through the agent's connection, and shows it to everyone who can
sign in to the proxy's dashboard ([Showing It as a Relayed Agent
Dashboard](agent-dashboard.md#showing-it-on-the-proxy)); [Direct and Relayed Agent
Dashboards](agent-dashboard.md#direct-and-relayed-agent-dashboards) compares the two. To keep the app's agent off every
proxy's screens page, set `settings.dashboard.showOnProxy = false` in the file's `prometheus-proxy.agent` section, or
call `setting("dashboard.showOnProxy", false)` in an `agent { }` block.

## The Agent's Connection

While the agent runs, `application.prometheusProxyAgent` is its
[`EmbeddedAgentInfo`](embedded-api.md#embeddedagentinfo), which reads its connection to the proxy live. It's null
while the agent is off. An agent that stops on its own, as a JVM `Error` such as an `OutOfMemoryError` stops it, keeps
its handle until the app stops, with `isRunning` false and `failure` what ended it. A route can show it:

```kotlin
--8<-- "ktor-plugin/src/test/kotlin/website/KtorPluginExample.kt:health"
```

The agent starts before the server listens on its port. The registry doesn't mind, but a scrape of the app's port,
from `paths` or the builder's `scrapeSelf`, can fail in that moment.

A server that can't listen, on a port another process holds, fails the app's start, and the app still exits. The
agent's thread doesn't keep the JVM running, and Ktor's shutdown hook stops the agent as the JVM exits. A
`metrics-port` or admin port that's on is the exception: that port's server does keep the JVM running.
`metrics-proxy-path` opens no port.

## Without the Plugin

[Configuring in Code](embedded-agent.md#configuring-in-code) on the Embedded Agent page starts the agent from any app,
in Ktor or not, with its settings built in code. The app stops it by calling `shutdown()`.

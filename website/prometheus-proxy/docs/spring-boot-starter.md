---
icon: lucide/sprout
---

# Spring Boot Starter

A Spring Boot app can run the [embedded agent](embedded-agent.md) with a dependency and a few properties. The starter,
`com.pambrose:prometheus-proxy-spring-boot-starter`, starts the agent with the app, serves the app's metrics to
Prometheus through the proxy, and reports the agent's connection in Actuator's health. The agent reads the app's
metrics registry in-process. The app needs no `/actuator/prometheus` endpoint, no credentials for one, and no web server
at all: a worker that consumes a queue is scraped as a web app is. It can keep `/actuator/prometheus` exposed for
debugging, which the agent doesn't use ([Metrics Served In-Process](embedded-agent.md#metrics-served-in-process)). The
[Spring Boot Demo](spring-boot-demo.md) runs it in a roastery app.

## You Need a Proxy

The agent connects out to a proxy, which Prometheus scrapes, so start one first. To try it on your machine, run the
Quick Start's [steps 1 and 2](getting-started.md#installation), then come back here;
[Embed](embed/index.md#you-need-a-proxy) gives the other ways. The `prometheus-proxy.agent.proxy` property tells the
agent where the proxy is. The example below reads it from `PROMETHEUS_PROXY`, and leaves the agent off without it.

## Adding the Dependency

=== "Gradle (Kotlin DSL)"

    ```kotlin
    --8<-- "EmbeddedAgentExamples.txt:starter-gradle-dependency"
    ```

=== "Maven"

    ```xml
    --8<-- "EmbeddedAgentExamples.txt:starter-maven-dependency"
    ```

The starter runs on Spring Boot 4.0 or later and Java 17 or later, and an app written in Kotlin compiles with Kotlin 2.4
or later. It's released with the agent, at the agent's version. On Spring Boot 4.0 or 4.1, it also needs the versions
below.

The starter brings Micrometer's Prometheus registry. With Actuator, or with `spring-boot-starter-micrometer-metrics` in
an app without it, Spring Boot puts the app's meters in a `PrometheusRegistry` bean, which the agent serves. Spring
Boot's dependency management sets that registry's version, as it does the app's dependencies'.

On Spring Boot 4.0 or 4.1, set `kotlin-coroutines.version` to `1.11.0` and `prometheus-client.version` to `1.10.0`.
Their dependency management sets kotlinx-coroutines and the Prometheus Java client below the versions the agent runs on.
Without the two properties, the agent doesn't start, and the reason it gives names each one. On Spring Boot 4.0.7 or
earlier, move to 4.0.8 or later, or set `netty.version` to `4.2.22.Final` as well: those releases also set a Netty the
agent's gRPC can't run on.

=== "Gradle (Kotlin DSL)"

    ```kotlin
    // build.gradle.kts, on Spring Boot 4.0 or 4.1, with the
    // io.spring.dependency-management plugin
    extra["kotlin-coroutines.version"] = "1.11.0"
    extra["prometheus-client.version"] = "1.10.0"
    ```

=== "Maven"

    ```xml
    <!-- pom.xml, under spring-boot-starter-parent 4.0 or 4.1 -->
    <properties>
      <kotlin-coroutines.version>1.11.0</kotlin-coroutines.version>
      <prometheus-client.version>1.10.0</prometheus-client.version>
    </properties>
    ```

## Configuring

Only the proxy is needed. Read it, and the rest, from the environment, so the agent stays off where it isn't set, as
on a developer's machine:

```yaml
--8<-- "spring-boot-starter/src/test/resources/website/application.yml:starter-yaml"
```

With that, the app gets:

- **An agent that starts and stops with the app.** It starts once the app is up, in the last lifecycle phase. It stops
  first on shutdown, before a graceful shutdown drains the web server: the agent disconnects, the proxy drops its
  paths, and no scrape reaches an app that's going away. The shutdown waits for that up to `stop-timeout`, 30 seconds
  by default. Spring's phase timeout doesn't cut it short, since the stop runs in the agent bean's `stop()`.
- **An app that exits when its work is done.** The agent's thread doesn't keep the JVM running. An app with no web
  server or other thread to hold it, such as a batch job, exits once `main` returns, and the context's shutdown stops
  the agent. To keep such an app running, set `spring.main.keep-alive: true`.
- **Its metrics at the proxy's `/roastery_metrics`,** the app's name followed by `_metrics`. The agent reads them from
  the app's registry for each scrape, and writes the format Prometheus asks for, within its limits and through the
  path's filter, as [Metrics Served In-Process](embedded-agent.md#metrics-served-in-process) describes. A name with
  characters the proxy refuses in a path, such as `Order Service`, gives `Order_Service_metrics`. Each run of
  whitespace, control characters, `?`, `#`, or `/` becomes one `_`, and those at the name's ends are left out.
- **An agent named for the app,** `roastery`. With build info, the build's version follows, as in `roastery-1.4.2`, so
  the proxy's dashboard tells an old deployment from a new one. `spring-boot-maven-plugin`'s `build-info` goal, or
  `springBoot { buildInfo() }` in Gradle, makes the build info.
- **A `prometheusAgent` health component,** with Actuator. It's UP while the agent is connected, with the agent's name
  and the proxy it reached, and UNKNOWN while it's off or reconnecting. An agent that has stopped for good, as a JVM
  `Error` such as an `OutOfMemoryError` stops it, is UNKNOWN with `proxy` `stopped`, and the failure's class, since it
  won't connect again until the app restarts. It's never DOWN, so a proxy that's away doesn't take the app out of a
  load balancer or have it restarted. `management.health.prometheusagent.enabled: false` leaves it out.
- **An app that runs without an agent that can't start.** The agent logs why and stays off: a setting it rejects,
  such as an unreadable certificate, doesn't stop the app. To have the app fail to start instead, also when there's no
  proxy, set `required: true`. To be told why, have a customizer add an `onFailure` handler
  ([below](#customizing-in-code)).

The app's replicas all get that one path, and only the last one to register it is scraped. For an app with more than
one, give each a separate path, such as `path: roastery_${HOSTNAME}_metrics` where the platform sets `HOSTNAME`, or set
`consolidated: true` and give the metrics a label for each replica. See
[An App with Several Replicas](embedded-agent.md#an-app-with-several-replicas).

Each property can also come straight from the environment, by Spring Boot's rules: `PROMETHEUSPROXY_AGENT_PROXY` sets
`prometheus-proxy.agent.proxy`.

As with any embedded agent, the agent's environment variables, such as `AGENT_TOKEN` or `PROXY_HOSTNAME`, take
precedence over its settings, and `PROXY_HOSTNAME` alone starts the agent. Give the app's variables other names, as
the example above does.

## See the First Scrape

Start the app with `PROMETHEUS_PROXY=localhost:50051` in its environment, for a proxy on the same machine. Spring
Boot's web server listens on 8080 by default, as the proxy's scrape port does, so on one machine, give the app another,
such as with `SERVER_PORT=8081`. Once the app has started, the agent logs, through the app's
[logging](embedded-debugging.md#logging), when it has connected and registered the path:

``` { .text .pp-output .pp-output--ok title="The app's log" }
Connected to proxy at localhost:50051 using plaintext
Registered in-process as /roastery_metrics with labels {} (static)
```

Without a proxy, the starter logs
`No proxy is set (prometheus-proxy.agent.proxy or PROXY_HOSTNAME), so the Prometheus agent stays off` instead. Scrape
the path through the proxy, as Prometheus will:

```bash
curl -i http://localhost:8080/roastery_metrics
```

``` { .text .pp-output .pp-output--ok title="curl's output, in part" }
HTTP/1.1 200 OK
Content-Type: text/plain; version=0.0.4; charset=utf-8

# HELP jvm_threads_live_threads The current number of live threads including both daemon and non-daemon threads
# TYPE jvm_threads_live_threads gauge
jvm_threads_live_threads 30.0
```

The body is the app's `PrometheusRegistry` bean, read in-process: Spring Boot's JVM and process metrics, and the app's
own meters, as `/actuator/prometheus` would serve them. <span class="pp-status pp-status--crit">404 Not Found</span>
means no agent has registered the path. Check the app's log for the `Registered` line;
[Debugging an Embedded Agent](embedded-debugging.md) shows where else to look.

Then give Prometheus a job for the path, with the proxy's host in place of `localhost` where Prometheus runs elsewhere,
and have it read the job:

```yaml
scrape_configs:
  - job_name: 'roastery'
    metrics_path: '/roastery_metrics'
    static_configs:
      - targets: ['localhost:8080']
```

!!! success "You're done when Prometheus shows `roastery` up"

    After Prometheus's next scrape, its target page (Status → Target health) shows `roastery` as up: Prometheus is
    scraping the app's registry, in-process, through the proxy.

## Properties

Each is under `prometheus-proxy.agent`, and an IDE completes and describes them from the starter's metadata.

| Property                   | Default                          | What it sets                                                                                                                                                                  |
|----------------------------|----------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `proxy`                    |                                  | The proxy, as `host` or `host:port` (the port defaults to 50051), or several, separated by commas, in the order the agent fails over through them. Unset, the agent stays off, unless a customizer, a `settings` key, or `PROXY_HOSTNAME` names one |
| `token`                    |                                  | The token the agent presents to the proxy, which has to match the proxy's                                                                                                     |
| `tls`                      | `false`                          | Whether the agent connects to the proxy over [TLS](security/tls.md) with no certificate set, trusting the proxy's certificate by the JVM's trust store, as for a public CA's; `trust-certificate` and `client-certificate` turn TLS on without it |
| `trust-certificate`        |                                  | The certificate the agent trusts the proxy's by, as PEM text or its base64, which turns [TLS](security/tls.md) on                                                             |
| `authority`                |                                  | The name the proxy's certificate was issued to, when it isn't the host the agent connects to; used with `trust-certificate`                                                   |
| `client-certificate`       |                                  | The agent's certificate chain, as PEM text or its base64, for a proxy that requires mutual TLS                                                                                |
| `client-key`               |                                  | The private key of `client-certificate`, as PEM text or its base64                                                                                                            |
| `name`                     | the app's name and build version | The agent's name, as the proxy's dashboard and logs show it; `Unnamed-` and the host without `spring.application.name`                                                        |
| `path`                     | the app's name, then `_metrics`  | The proxy's path the app's metrics are served at; `application_metrics` without `spring.application.name`. Since 4.8.0, the name's whitespace, control characters, `?`, `#`, and `/` become `_`, a run of them one, so `Order Service` gives `Order_Service_metrics` |
| `labels.<name>`            |                                  | The labels of the app's path, in the proxy's [service discovery](service-discovery.md)                                                                                        |
| `source`                   | `registry`                       | `registry` serves the app's `PrometheusRegistry` bean; `none` serves only `paths` and what a customizer adds                                                                  |
| `paths[n].path`, `.url`    |                                  | Another target the agent scrapes over HTTP, served at a separate path, with `.username`, `.password`, and `.labels.<name>`; an entry without a path or a URL fails the agent's start   |
| `consolidated`             | `false`                          | Whether the agent registers its paths in [consolidated mode](advanced.md#consolidated-mode), alongside other agents serving them                                               |
| `metrics-port`             |                                  | The port of the agent's own metrics, which are off without one, for a scraper on the app's network ([Port or Proxy Path](monitoring.md#port-or-proxy-path))     |
| `metrics-proxy-path`       |                                  | The proxy's path the [agent's own metrics](embedded-agent.md#the-agents-own-metrics) are served at, read in-process, with no port; off without one. They stay apart from the app's path, whose JVM metrics they'd repeat |
| `metrics-proxy-path-labels.<name>` |                          | The labels of `metrics-proxy-path`, in the proxy's [service discovery](service-discovery.md)                                                                                   |
| `dashboard.port`, `.host`  |                                  | The agent's direct [dashboard](agent-dashboard.md), off without a port, listening on every interface unless `host` names one, such as `127.0.0.1`                             |
| `dashboard.password`       |                                  | Requires a login to the direct dashboard, as `dashboard.username` (`admin` by default)                                                                                        |
| `required`                 | `false`                          | Whether the app fails to start when the agent can't, or has no proxy                                                                                                          |
| `stop-timeout`             | `30s`                            | Since 4.8.0, how long the app's shutdown waits for the agent's stop, more than zero, as a number of seconds or a duration such as `10s` or `PT10S`; once it's up, the app stops anyway, and the agent goes on stopping |
| `settings.<key>`           |                                  | Any other [agent setting](configuration/agent.md), by its key under `agent`, such as `settings.scrapeTimeoutSecs: 20`. It takes precedence over the properties above        |
| `enabled`                  | `true`                           | Whether to run the agent at all                                                                                                                                               |

Spell a `settings` key as the agent does, `settings.proxy.httpProxy`, not `settings.proxy.http-proxy`: another spelling
has no effect, and the agent's warning names the nearest setting. A key keeps its case only in a properties or YAML
file: Spring Boot lowercases one read from an environment variable, which then names no setting. The starter logs the
settings as it starts the agent, with each secret, and the value of any key the agent doesn't know, only as set or not.

An empty list, `[]` in YAML, or an empty value is an empty list for a setting that takes one, so a
[metric filter](configuration/agent.md#metric-filtering) that only denies can write `metricNameAllow: []` under
`settings.filters`. An empty `metricNameAllow` allows every metric. Through 4.11.0, either kept the agent off.

A proxy with agent screens on shows the agent's relayed dashboard on its screens page, whether or not `dashboard.port`
turns its direct dashboard on. The proxy reaches it through the agent's connection, and shows it to everyone who can
sign in to the proxy's dashboard ([Showing It as a Relayed Agent
Dashboard](agent-dashboard.md#showing-it-on-the-proxy)); [Direct and Relayed Agent
Dashboards](agent-dashboard.md#direct-and-relayed-agent-dashboards) compares the two. To keep the app's agent off every
proxy's screens page, set `prometheus-proxy.agent.settings.dashboard.showOnProxy` to `false` in a properties or YAML
file.

### Secrets in Actuator's Endpoints

Actuator's `env` and `configprops` endpoints show the app's properties and environment, the agent's `token` and
`client-key` among them, and by default mask every value. An app that has them show values
(`management.endpoint.env.show-values` or `management.endpoint.configprops.show-values`) masks only what its
`SanitizingFunction` beans do. Spring Boot's likely-sensitive keys, `ifLikelySensitive()`, cover the agent's `token`,
`client-key`, and passwords, but not a key ending in `pem`, such as a `settings.tls.privateKeyPem` property or a
`PRIVATE_KEY_PEM` environment variable, nor the URL of
[an HTTP proxy](configuration/agent.md#going-out-through-an-http-proxy), which can hold a login:
`settings.proxy.httpProxy` or `HTTPS_PROXY`. This bean masks them all:

```java
--8<-- "spring-boot-starter/src/test/java/website/ActuatorSanitizing.java:actuator-sanitizer"
```

## Customizing in Code

For what properties can't hold, such as a certificate the app reads from a secret store, or a registry that isn't a
bean, add a `PrometheusProxyAgentCustomizer` bean. It's given the agent's
[`EmbeddedAgentConfig.Builder`](embedded-api.md#embeddedagentconfig) once the properties are applied, just before the
agent starts. Several customizers run in their `@Order`, each after the one before.

A builder method a customizer calls replaces what a property set. A `settings.<key>` property is the exception: it
takes precedence over the builder's methods, as anything `setting()` sets does, so change one with `setting()` and its
key. The starter decides whether to start the agent once the customizers have run, so a customizer can give it its
proxy, as `fromEnvironment()` does.

Since 4.8.0, a customizer can also add an `onFailure` handler, such as
`builder.onFailure((reason, e) -> alerts.send(reason))`. It's told why an agent that isn't `required` couldn't start,
as the log gives it, so the app can report it somewhere else too. That includes a property the builder can't take,
such as a `stop-timeout` of zero, and a customizer that throws. The starter runs every customizer whatever failed, so
each one's handler is added before they're told.

```java
--8<-- "spring-boot-starter/src/test/java/website/AgentCustomizations.java:starter-customizer"
```

The agent is the `PrometheusProxyAgent` bean. Its `agent()` gives the running agent's
[`EmbeddedAgentInfo`](embedded-api.md#embeddedagentinfo), or nothing while it's off. An app's own `PrometheusProxyAgent`
bean takes the place of the starter's, and has the health component. An app with more than one has no health
component, since it couldn't choose between them.

## Spring Boot's Versions of the Agent's Libraries

Spring Boot's dependency management sets the versions of the libraries it knows, some of the agent's among them, and
some of those are older than the agent's own. The agent runs with Spring Boot 4.2's, and with 4.0's and 4.1's once the
versions [above](#adding-the-dependency) are set. The starter's tests run it at 4.2's, and at 4.0's last release's with
the first two set. The [Spring Boot Demo](spring-boot-demo.md#spring-boots-versions-of-the-agents-libraries) runs it at
4.2's, and its `./demo.sh versions` shows which are older.

Were a Spring Boot release to break the agent, set that library to the agent's version in the app's pom. Use the
property Spring Boot names it by, such as `kotlin-coroutines.version`, `prometheus-client.version`,
`grpc-java.version`, or `netty.version`; Spring Boot's
[Version Properties](https://docs.spring.io/spring-boot/appendix/dependency-versions/properties.html) lists one for
every library it manages. netty-tcnative has none, since Netty's BOM sets it: pin `netty-tcnative-classes` and
`netty-tcnative-boringssl-static`, with each native's classifier, in the pom's `dependencyManagement`.

## Without the Starter

An app can wire the agent itself, with the builder from [Configuring in Code](embedded-agent.md#configuring-in-code)
and a few beans. Each of these does part of what the starter does:

- **Start and stop it from a `SmartLifecycle` bean** in the last phase, the default. The agent then starts once the web
  server is serving, so its first scrape finds the app's metrics. It stops first on shutdown, before the web server
  drains: the agent disconnects, the proxy drops its paths, and no scrape reaches a server that's going away.
- **Read the app's metrics in-process,** with `source` and the app's `PrometheusRegistry` bean
  ([Metrics Served In-Process](embedded-agent.md#metrics-served-in-process)). `/actuator/prometheus` then needn't be
  exposed at all.
- **Or scrape Actuator's endpoint.** With `micrometer-registry-prometheus` on the classpath, add `prometheus` to
  `management.endpoints.web.exposure.include`, which exposes only `health` by default. Actuator then serves the metrics
  at `/actuator/prometheus`: give `scrapeSelf` `"actuator/prometheus"` as its `metricsPath`, with the credentials the
  app's Spring Security asks for.
- **Hold the settings in a `@ConfigurationProperties` record,** with `application.yml` reading each from the
  environment, as `${PROMETHEUS_AGENT_TOKEN:}` does. Give it a `toString` that leaves the secrets out, so the app can
  log it.
- **Set the library versions** the agent needs on Spring Boot 4.0 or 4.1, as [above](#adding-the-dependency), and
  read [Spring Boot's Versions of the Agent's Libraries](#spring-boots-versions-of-the-agents-libraries).
- **Report the agent in `/actuator/health`** with a health indicator, from `EmbeddedAgentInfo.isConnected` and
  `proxyEndpoint`. Report UP while it's connected, and UNKNOWN, not DOWN, while it's off or reconnecting, so a lost
  proxy leaves the app's health UP. `isRunning` tells a reconnect from an agent that stopped, and `failure` why.
- **Configure its logging** in the app's, as [Logging](embedded-debugging.md#logging) describes.

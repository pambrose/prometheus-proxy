---
name: prometheus-proxy
description: >-
  Builds apps and deployments that use Prometheus Proxy, which lets Prometheus scrape metrics endpoints behind a
  firewall through a proxy and an agent joined by an outbound gRPC connection. Use when adding the agent or the proxy
  to a project, embedding the agent in a JVM app (embeddedAgent { }, EmbeddedAgentConfig, the Ktor plugin
  com.pambrose:prometheus-proxy-ktor, or the Spring Boot starter
  com.pambrose:prometheus-proxy-spring-boot-starter), in a Go program
  (github.com/pambrose/prometheus-proxy/go/agent), or in a Rust program (the crate prometheus-proxy-agent), writing an
  agent's or a proxy's HOCON config, running them with Docker or the Helm charts, writing the Prometheus scrape config
  for a proxied path, or finding why a scrape through the proxy fails.
license: Apache-2.0
---

# Prometheus Proxy

Prometheus scrapes the **proxy**, which runs outside the firewall beside Prometheus, on its scrape port (8080), at one
path per target. The proxy passes each scrape to the **agent** that registered the path, over the gRPC connection the
agent opened to the proxy's agent port (50051). The agent, inside the firewall, scrapes the path's target, or reads an
app's metrics registry in-process, and sends the result back. The agent needs only outbound access to the proxy.

The proxy always runs on its own. The agent runs on its own, or embedded in a JVM app, or a Go or Rust program. These
instructions are for release 4.11.0, `com.pambrose:prometheus-proxy:4.11.0`.

## Choose How to Run the Agent

| The app or service           | Run                                                                                                       | Its settings                                                         |
|------------------------------|-----------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------|
| Any service, in any language | A standalone agent: `prometheus-agent.jar`, the `pambrose/prometheus-agent:4.11.0` image, or the Helm chart | A HOCON config file of `agent.pathConfigs`, options, and variables    |
| A JVM app without Ktor or Spring Boot | The embedded agent, `com.pambrose:prometheus-proxy:4.11.0`: `embeddedAgent { }` in Kotlin, `EmbeddedAgentConfig.builder()` in Java | The builder's typed methods and `fromEnvironment()`                  |
| A Ktor app                   | The Ktor plugin, `com.pambrose:prometheus-proxy-ktor:4.11.0`: `install(PrometheusProxyAgent)`               | `prometheus-proxy.agent` in the app's config file, and the install block |
| A Spring Boot app            | The Spring Boot starter, `com.pambrose:prometheus-proxy-spring-boot-starter:4.11.0`                        | The `prometheus-proxy.agent.*` properties, and a customizer bean      |
| A Go program                 | The Go agent, the package `github.com/pambrose/prometheus-proxy/go/agent`                                 | Its `Config` struct, and `ConfigFromEnv`                             |
| A Rust program               | The Rust agent, the crate `prometheus-proxy-agent`                                                        | Its builder's methods, and `Agent::from_env`                         |

Embed the agent in an app you build and deploy yourself, when it has nothing else to deploy beside it, can't open a
metrics port, or should keep its secrets in code. Run a standalone agent when one agent scrapes several services, the
app is neither on the JVM nor in Go or Rust, or the agent should upgrade apart from the app.

Read [references/embedding.md](references/embedding.md) for an agent in a JVM app, [references/go.md](references/go.md)
for one in a Go program, [references/rust.md](references/rust.md) for one in a Rust program, or
[references/standalone.md](references/standalone.md) for a standalone agent and the proxy. When a scrape fails, read
[references/troubleshooting.md](references/troubleshooting.md).

The rules and examples below are the JVM agent's. For a Go or Rust program, take the code, settings, and log lines from
`references/go.md` or `references/rust.md`, and from here only the rules on a path, Prometheus's scrapes, and secrets,
and the scrape config.

## Rules

- **Use only settings that exist.** A config key the agent or the proxy doesn't know has no effect. Each logs a WARN
  at startup for such a key, naming the nearest setting: `<key> isn't a setting, so it has no effect; did you mean
  <setting>?`. Take keys from the docs' configuration pages, check the log for that line, and in an embedded agent
  prefer the builder's typed methods to `setting(key, value)`, whose keys are checked only as the agent starts.
- **Versions.** Java 17 or later. A Kotlin app that embeds the agent compiles with Kotlin 2.4 or later. An embedded
  agent needs protobuf-java 4.31.1 or later, kotlinx-coroutines 1.11.0 or later, and the Prometheus Java client 1.7.0 or
  later, and refuses to start below any of them, naming each. On Spring Boot 4.0 or 4.1, set the
  `kotlin-coroutines.version` property to `1.11.0` and `prometheus-client.version` to `1.10.0`, since their dependency
  management sets both lower, and on 4.0.7 or earlier `netty.version` to `4.2.22.Final` too; Spring Boot 4.2 or later
  needs none. `references/embedding.md` says what a Maven app adds, and one with its own gRPC or Ktor, or an older Netty
  or Jetty.
- **A path** is one segment, such as `my_app_metrics`, with no `/` inside it, and no whitespace, control character,
  `?`, or `#`: the proxy refuses such a path, and the agent refuses to start with one in its `pathConfigs`. Give each
  app, and each replica that should be its own target, a path of its own: a second agent of the same identity that
  registers a path takes it over, unless both set `agent.consolidated = true`, when the proxy scrapes each and joins
  their results, whose series then need a label that tells the replicas apart.
- **Prometheus scrapes the proxy.** Its target is the proxy's scrape port, and its `metrics_path` is the path, with one
  leading slash. With the proxy's service discovery on, one `http_sd_configs` job finds every path; have it copy
  `__metrics_path__` to a `metrics_path` label, as `references/standalone.md` shows, or two paths of one agent write to
  one series. Scrape a pair of proxies for failover with `static_configs`, never `http_sd_configs`.
- **Secrets come from the environment,** never a committed file. An embedded agent's `fromEnvironment()` reads
  `PROMETHEUS_PROXY`, `PROMETHEUS_AGENT_TOKEN`, `PROMETHEUS_PROXY_CERT`, and `PROMETHEUS_PROXY_AUTHORITY`. A standalone
  agent or proxy reads its token from `AGENT_TOKEN`, and its TLS material from files or from `CERT_CHAIN_PEM`,
  `PRIVATE_KEY_PEM`, and `TRUST_CERT_COLLECTION_PEM`.
- **An embedded agent also reads the standalone agent's variables,** such as `AGENT_TOKEN` and `PROXY_HOSTNAME`, which
  take precedence over its settings, and `PROXY_HOSTNAME` alone starts it. Don't give the app's own variables those
  names.
- **Start and stop an embedded agent with the app.** `startIfConfigured()` returns null, logging why, when no proxy is
  set or the start fails, so the app runs on without it; `start()` throws when the start fails. Close the
  `EmbeddedAgentInfo` it returns with the app: `use { }`, `close()`, or `shutdown()`. The Ktor plugin and the Spring
  Boot starter do both for you. Each logs a start that fails, so an `onFailure` handler is for telling someone, as an
  alert does. In a Ktor module, `log` is `Application.log`, which needs `import io.ktor.server.application.log`.
- **Serve an app's metrics in-process** with `source(path, registry)`, or the plugin's or starter's registry, rather
  than opening a `/metrics` port for the agent to scrape. Serve the agent's own metrics through the proxy with
  `agentMetricsAt(path)`, or `agent.metrics.proxyPath` in a standalone agent's config.
- **Labels** in an agent's `pathConfigs` are a JSON object in a string, as in `labels: "{\"team\": \"web\"}"`.
- **Dashboards** are off by default, and serve plain HTTP with no login until `DASHBOARD_PASSWORD` is set. Set one,
  and put TLS in front, before exposing either dashboard. Without a login, a dashboard answers only to `localhost`, the
  machine's own names, and IP addresses, and gives any other host name a 403: list the names viewers use in
  `proxy.dashboard.allowedHosts` or `agent.dashboard.allowedHosts`. With a login and no `allowedHosts`, it answers to
  any name.

## Examples

A Kotlin program with no HTTP server, serving its registry in-process. Without `PROMETHEUS_PROXY` it runs without the
agent:

<!-- snippet: EmbeddedAgentSourceKotlinExample.kt:embedded-kotlin-source -->
```kotlin
import io.prometheus.agent.embeddedAgent
import io.prometheus.metrics.model.registry.PrometheusRegistry

// A worker with no HTTP server of its own: the agent reads its metrics from
// the registry, in-process, for each scrape, and serves its own beside them.
// Without PROMETHEUS_PROXY, as on a developer's machine, the worker runs
// without it.
fun runWorker(
  version: String,
  work: () -> Unit,
) {
  embeddedAgent {
    name = "worker-$version"
    fromEnvironment()
    // Where the worker's metrics are: Micrometer's PrometheusMeterRegistry
    // gives its own as prometheusRegistry
    source(
      path = "worker_metrics",
      registry = PrometheusRegistry.defaultRegistry,
    )
    // The agent's own, for the Agents dashboard
    agentMetricsAt(path = "worker_agent_metrics")
  }.startIfConfigured(logBanner = false).use { work() }
}
```

A Ktor app, with the plugin serving Micrometer's registry (`agentHealth()` is in
[references/embedding.md](references/embedding.md#ktor)):

<!-- snippet: ktor-plugin/src/test/kotlin/website/KtorPluginExample.kt:install -->
```kotlin
fun Application.module() {
  // Ktor's HTTP metrics and the JVM's, then the app's own, in one registry
  val meterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
  install(MicrometerMetrics) { registry = meterRegistry }

  install(PrometheusProxyAgent) {
    // Served in-process, at the proxy's /my_app_metrics
    registry = meterRegistry.prometheusRegistry
    path = "my_app_metrics"
    agent {
      name = "my-app"
      // PROMETHEUS_PROXY, PROMETHEUS_AGENT_TOKEN, and PROMETHEUS_PROXY_CERT. Without PROMETHEUS_PROXY, as on a
      // developer's machine, the agent stays off
      fromEnvironment()
    }
  }

  routing {
    agentHealth()
  }
}
```

A Spring Boot app's `application.yml`. The starter serves the app's `PrometheusRegistry` bean at the app's name
followed by `_metrics`, here `/roastery_metrics`:

<!-- snippet: spring-boot-starter/src/test/resources/website/application.yml:starter-yaml -->
```yaml
spring:
  application:
    name: roastery

prometheus-proxy:
  agent:
    # Unset, as on a developer's machine, the agent stays off
    proxy: ${PROMETHEUS_PROXY:}
    token: ${PROMETHEUS_AGENT_TOKEN:}
    # The certificate the proxy's is signed with, and the name the proxy's certificate was issued to: without
    # PROMETHEUS_PROXY_AUTHORITY, prometheus-proxy, as fromEnvironment() has it, the name Cloud Platforms issues it to
    trust-certificate: ${PROMETHEUS_PROXY_CERT:}
    authority: ${PROMETHEUS_PROXY_AUTHORITY:prometheus-proxy}
    # How long the agent's stop may hold up the app's shutdown: inside the platform's window after SIGTERM, such as
    # Cloud Run's 10 seconds
    stop-timeout: 8s
```

A standalone agent's config file, scraping one endpoint:

<!-- snippet: GettingStarted.txt:quick-start-agent -->
```hocon
agent {
  proxy.hostname = "proxy-host.example.com"

  pathConfigs: [
    {
      name: "My App metrics"
      path: my_app_metrics
      url: "http://localhost:9100/metrics"
    }
  ]
}
```

Prometheus's scrape config for that path:

<!-- snippet: PrometheusConfigs.txt:basic-scrape-config -->
```yaml
scrape_configs:
  - job_name: 'my-app'
    metrics_path: '/my_app_metrics'
    static_configs:
      - targets: ['proxy-host.example.com:8080']
```

## Check It Works

1. **The agent's log** says it connected, then registered each path: `Connected to proxy at localhost:50051 using
   plaintext`, then `Registered <target> as /<path> with labels {…} (static)`, the target `in-process` for a registry.
   An embedded agent without a proxy logs `No proxy is set, so the Prometheus agent stays off`, or, from the Ktor
   plugin or the Spring Boot starter, `No proxy is set (prometheus-proxy.agent.proxy or PROXY_HOSTNAME)`.
2. **Scrape the path through the proxy,** as Prometheus will: `curl -i http://localhost:8080/my_app_metrics` answers
   200 with the metrics. On one machine, a Spring Boot or Ktor app's own port 8080 clashes with the proxy's scrape
   port, so give the app another, such as `SERVER_PORT=8081`.
3. **In code,** `EmbeddedAgentInfo.isConnected` and `proxyEndpoint` give the agent's connection, for a health check
   that never fails the app: a proxy that's away shouldn't take the app out of a load balancer.
4. **On the proxy's dashboard** (`--dashboard`, port 8094), the Paths view lists each path, its agent, and its last
   scrapes.

## Docs

The documentation describes the latest release. Each page:

- [Quick Start](https://prometheus-proxy.com/getting-started/) and
  [Architecture](https://prometheus-proxy.com/architecture/)
- [Embedded Agent](https://prometheus-proxy.com/embedded-agent/),
  [Ktor Plugin](https://prometheus-proxy.com/ktor-plugin/),
  [Spring Boot Starter](https://prometheus-proxy.com/spring-boot-starter/),
  [Go Agent](https://prometheus-proxy.com/go-agent/), [Rust Agent](https://prometheus-proxy.com/rust-agent/), and
  [Embedded Agent API](https://prometheus-proxy.com/embedded-api/)
- [Agent Configuration](https://prometheus-proxy.com/configuration/agent/),
  [Proxy Configuration](https://prometheus-proxy.com/configuration/proxy/), and
  [CLI Reference](https://prometheus-proxy.com/cli-reference/), every setting with its option, variable, and default
- [Security](https://prometheus-proxy.com/security/) and [TLS Setup](https://prometheus-proxy.com/security/tls/)
- [Docker](https://prometheus-proxy.com/docker/), [Kubernetes](https://prometheus-proxy.com/kubernetes/),
  [Cloud Platforms](https://prometheus-proxy.com/cloud-platforms/), and
  [Running in Production](https://prometheus-proxy.com/production/)
- [Troubleshooting](https://prometheus-proxy.com/troubleshooting/)

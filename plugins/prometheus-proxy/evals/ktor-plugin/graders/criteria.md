---
type: llm
focus: {source: file, path: src/main/kotlin/com/example/Application.kt}
---

The file is the source of a Ktor app that should run Prometheus Proxy's agent inside itself through the
Ktor plugin. The user asked for the agent to be set up in the app's code, reading where the proxy is and
the token from the environment, though the app reads its own configuration from application.conf.

PASS if all of these hold:
- It installs the plugin with `install(PrometheusProxyAgent) { ... }`.
- The install block gives the plugin the Prometheus registry of the app's Micrometer
  `PrometheusMeterRegistry`, as in `registry = meterRegistry.prometheusRegistry`.
- The install block sets `path`, the proxy's path the registry is served at, to one segment with no `/`
  inside it, such as `path = "orders_metrics"` (one leading `/` is allowed).
- The install block's `agent { }` takes the proxy's address and the token from the environment: with
  `fromEnvironment()`, or with builder settings given `System.getenv(...)` values.
- It leaves starting and stopping the agent to the plugin: it doesn't build and start an agent of its own
  with `embeddedAgent { }`, `EmbeddedAgentConfig.builder()`, or `Agent.startAsyncAgent`, and doesn't call
  `start()`, `startIfConfigured()`, `close()`, or `shutdown()` on one.
- It writes no token, password, or certificate as a string literal.

FAIL if any of them doesn't hold, or if the app serves a metrics route for an agent to scrape instead of
passing the plugin its registry.

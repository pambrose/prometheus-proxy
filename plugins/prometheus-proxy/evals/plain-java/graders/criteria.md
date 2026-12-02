---
type: llm
focus: {source: file, path: src/main/java/com/example/worker/Worker.java}
---

The file is a Java 17 worker with no framework and no HTTP server, which takes jobs off a queue in a loop
until it's stopped, records its metrics with the Prometheus Java client, and should run Prometheus Proxy's
agent inside itself. Nothing gives the proxy's address, so it comes from the environment, and the proxy
requires a token.

PASS if all of these hold:
- It builds the agent's settings with `EmbeddedAgentConfig.builder()`.
- It takes the proxy's address and the token from the environment, never as literals: with the builder's
  `fromEnvironment()`, which reads `PROMETHEUS_PROXY` and `PROMETHEUS_AGENT_TOKEN`; by passing
  `System.getenv(...)` values to `proxy(...)` and `token(...)`; or by setting neither, leaving them to the
  variables the embedded agent reads itself, `PROXY_HOSTNAME` and `AGENT_TOKEN`.
- It serves the worker's Prometheus Java client registry in-process, with the builder's
  `source(path, registry)`, such as `.source("worker_metrics", PrometheusRegistry.defaultRegistry)`, at a
  path of one segment with no `/` inside it, and opens no HTTP server or port for metrics.
- It starts the agent with `startIfConfigured(...)` or `start()`.
- It closes the `EmbeddedAgentInfo` the start returned when the worker stops, also when the JVM is stopped
  with SIGTERM: for example, a shutdown hook ends the loop and waits for `main`, whose try-with-resources
  closes the handle, or a shutdown hook calls the handle's `close()` or `shutdown()`. A try-with-resources
  around a loop that nothing ends, with no shutdown hook, fails this.

FAIL if any of them doesn't hold.

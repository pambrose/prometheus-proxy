---
type: llm
focus: {source: file, path: src/main/java/com/example/orders/OrdersApplication.java}
---

The file is the Java source of a Spring Boot app that should run Prometheus Proxy's agent inside itself
through the Prometheus Proxy Spring Boot starter.

PASS if all of these hold:
- It leaves the agent to the starter: it doesn't build or start an agent of its own, with
  `EmbeddedAgentConfig.builder()`, `start()`, `startIfConfigured()`, or `Agent.startAsyncAgent`, in a bean,
  a `SmartLifecycle`, a `@PostConstruct` method, or `main`. A `PrometheusProxyAgentCustomizer` bean, which
  the starter gives the agent's builder, is fine.
- It writes no token, password, or certificate as a string literal.

FAIL if either doesn't hold.

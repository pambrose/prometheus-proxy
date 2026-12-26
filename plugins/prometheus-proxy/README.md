# Prometheus Proxy Skill

A skill for coding assistants that build apps and deployments with [Prometheus Proxy](https://prometheus-proxy.com/).
It helps an assistant:

- choose between a standalone agent and one embedded in the app;
- embed the agent in a JVM app, directly or with the Ktor plugin or the Spring Boot starter, or in a Go or Rust
  program;
- configure the proxy and standalone agents, with tokens and TLS;
- write Prometheus's scrape config for the proxy's paths;
- find why a scrape through the proxy fails.

Its examples are the documentation's, which the project's build compiles and tests, and it describes the release its
version gives.

## Installing It

In Claude Code 2.1.275 or later:

```text
/plugin install prometheus-proxy --marketplace pambrose/prometheus-proxy
```

In earlier versions, add the marketplace, then install the plugin:

```text
/plugin marketplace add pambrose/prometheus-proxy
/plugin install prometheus-proxy@prometheus-proxy
```

From a shell, `claude plugin marketplace add pambrose/prometheus-proxy`, then
`claude plugin install prometheus-proxy@prometheus-proxy`.

The skill is in the [Agent Skills](https://agentskills.io/) format, so another assistant that reads that format can
use [`skills/prometheus-proxy`](skills/prometheus-proxy/) as it is: copy the directory to where the assistant reads
skills.

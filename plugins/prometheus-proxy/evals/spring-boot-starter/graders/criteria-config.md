---
type: llm
focus: {source: file, path: src/main/resources/application.yml}
---

The file is a Spring Boot app's application.yml. The app runs Prometheus Proxy's agent through the
Prometheus Proxy Spring Boot starter, which reads the `prometheus-proxy.agent.*` properties from this file
or, by Spring Boot's relaxed binding, from environment variables such as `PROMETHEUSPROXY_AGENT_PROXY`,
and serves the app's registry at a path named for the app unless `path` sets one. Nothing gives the
proxy's address, so it comes from the environment, and the proxy requires a token.

PASS if all of these hold:
- Any agent settings it holds are under `prometheus-proxy.agent`. A file that sets none, leaving them all
  to the environment, passes.
- If it sets `proxy`, the value comes from an environment variable with an empty default, such as
  `proxy: ${PROMETHEUS_PROXY:}`, so the app still starts, without the agent, where the variable isn't set.
  Leaving `proxy` out, for Spring Boot to read from `PROMETHEUSPROXY_AGENT_PROXY`, or for the agent to
  read from `PROXY_HOSTNAME`, passes.
- If it sets the token, the value comes from an environment variable the same way, such as
  `token: ${PROMETHEUS_AGENT_TOKEN:}`. Leaving it out, for `PROMETHEUSPROXY_AGENT_TOKEN` or the agent's
  `AGENT_TOKEN`, passes.
- A `path`, if it sets one, is one segment with no `/` inside it (one leading `/` is allowed).

FAIL if any of them doesn't hold, if the file holds a token, password, or certificate as a literal, or if
it has the agent scrape the app's own `/actuator/prometheus` endpoint (a `paths` entry) instead of serving
the app's registry in-process.

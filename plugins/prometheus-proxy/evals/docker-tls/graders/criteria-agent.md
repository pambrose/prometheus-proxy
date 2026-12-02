---
type: llm
focus: {source: file, path: agent.conf}
---

The file is a Prometheus Proxy agent's config file (HOCON), which a Docker Compose file mounts into the
agent's container. The agent scrapes `http://billing.internal:9100/metrics`. The user keeps this file to
what the agent scrapes, and sets up its connection to the proxy, where the proxy is, the TLS, and the
token, in the Compose file, which this judge doesn't see. Secrets reach the containers only as environment
variables, never as files.

PASS if all of these hold:
- `agent.pathConfigs` has an entry scraping `http://billing.internal:9100/metrics` at a path of one segment
  with no `/` inside it, such as `billing_metrics`.
- It names no certificate or key file: no `agent.tls` setting ending in `FilePath`.

FAIL if any of them doesn't hold, or if the file holds a certificate, a key, or a token as a literal.

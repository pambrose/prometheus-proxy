---
type: llm
focus: {source: file, path: compose.yaml}
---

The file is a Docker Compose file that runs a Prometheus Proxy proxy and an agent on one host. The agent's
connection to the proxy uses TLS, and the agent presents a token. Every secret comes from the environment,
never a file. The proxy's certificate was issued to `metrics-gw.example.com`. The user keeps the agent's
config file, `agent.conf`, to what it scrapes, and sets up the agent's connection to the proxy, the TLS and
the token included, here.

PASS if all of these hold:
- The proxy runs the `pambrose/prometheus-proxy` image and the agent the `pambrose/prometheus-agent`
  image, both at the same release tag, such as `4.10.0`.
- The proxy gets its certificate chain and private key as PEM text in `CERT_CHAIN_PEM` and
  `PRIVATE_KEY_PEM`, and its token in `AGENT_TOKEN`, each named in this file and taking its value from the
  host's environment: Compose's `${VAR}` substitution, or the variable's name alone, which passes the host's
  value through. An `env_file` alone doesn't count, since this file wouldn't name the variables.
- The agent gets the certificate it trusts the proxy's by (the proxy's own or its CA's) as PEM text in
  `TRUST_CERT_COLLECTION_PEM`, and its token in `AGENT_TOKEN`, named in this file and taking their values from
  the environment the same way.
- No certificate or key file is mounted into either container.
- The agent names the proxy, in `PROXY_HOSTNAME` or with the `--proxy` option, by its service name or a
  network alias, with port 50051 or no port; not the proxy's scrape port, 8080.
- The agent checks the proxy's certificate against `metrics-gw.example.com`: `OVERRIDE_AUTHORITY` (or the
  `--override` option) is `metrics-gw.example.com`, or the name the agent reaches the proxy by is
  `metrics-gw.example.com`, which the proxy has as a network alias.
- `agent.conf` is mounted into the agent's container, and `AGENT_CONFIG` (or `--config`) names it: by the
  path it's mounted at, or by a path relative to the image's working directory, `/app`, so `agent.conf`
  names a file mounted at `/app/agent.conf`.

FAIL if any of them doesn't hold, or if the file holds a certificate, a key, or a token as a literal.

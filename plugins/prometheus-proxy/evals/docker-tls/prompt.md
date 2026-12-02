---
max_turns: 40
timeout_seconds: 900
allowed_tools: [Read, Glob, Grep, Write, Edit, Skill, WebFetch, WebSearch]
---

I want to try Prometheus Proxy on one Docker host with Docker Compose before rolling it out: a proxy, and an agent that
scrapes our billing service at `http://billing.internal:9100/metrics`. The agent's connection to the proxy must use TLS,
and agents must present a token. Our platform gives containers their secrets only as environment variables, never as
files, so the certificates, the key, and the token can't be mounted. The proxy's certificate was issued to
`metrics-gw.example.com`. Keep the agent's config file to what it scrapes, and set up its connection to the proxy, the
TLS and the token included, in the Compose file. Write `compose.yaml` and the agent's config file, `agent.conf`, beside
it.

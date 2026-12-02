---
max_turns: 40
timeout_seconds: 900
allowed_tools: [Read, Glob, Grep, Write, Edit, Skill, WebFetch, WebSearch]
---

We run two Prometheus Proxy proxies for high availability, at `gw-a.example.com` and `gw-b.example.com`, with `gw-a` the
primary. Write `agent.conf` for an agent that scrapes our API at `http://api.internal:9100/metrics` and connects to
`gw-b` when it can't reach `gw-a`, and `prometheus.yml` for a Prometheus that keeps getting the API's metrics
through whichever proxy the agent is connected to.

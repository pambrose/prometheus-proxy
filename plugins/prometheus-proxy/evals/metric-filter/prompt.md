---
max_turns: 40
timeout_seconds: 900
allowed_tools: [Read, Glob, Grep, Write, Edit, Skill, WebFetch, WebSearch]
---

A Prometheus Proxy agent behind our firewall scrapes a Go service at `http://ledger.internal:2112/metrics` and sends its
metrics to our proxy at `gw.example.com` over a slow, metered link. Most of what it sends is the Go runtime's `go_`
metrics and the `process_` metrics, which we never use. Write `agent.conf` for the agent so those are dropped before
they cross the link.

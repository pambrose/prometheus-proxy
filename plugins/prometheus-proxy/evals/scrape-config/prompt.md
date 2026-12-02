---
max_turns: 40
timeout_seconds: 900
allowed_tools: [Read, Glob, Grep, Write, Edit, Skill, WebFetch, WebSearch]
---

Prometheus Proxy runs beside our Prometheus at `gw.example.com`, and the agents behind our firewall serve two apps
through it, at the proxy's paths `billing_metrics` and `inventory_metrics`. Write `prometheus.yml` so Prometheus scrapes
both apps' metrics through the proxy.

---
type: llm
focus: {source: file, path: agent.conf}
---

The file is a Prometheus Proxy agent's config file (HOCON). The agent scrapes
`http://api.internal:9100/metrics`, and connects to the proxy `gw-a.example.com`, and to
`gw-b.example.com` only while it can't reach `gw-a`.

PASS if all of these hold:
- `agent.proxy.endpoints` lists both proxies in that order, `gw-a.example.com` first, each with the
  agent port, 50051, or no port, which means 50051.
- `agent.pathConfigs` has an entry scraping `http://api.internal:9100/metrics` at a path of one segment
  with no `/` inside it, such as `api_metrics`.

FAIL if either doesn't hold, if it names the proxies only in `agent.proxy.hostname`, which takes one proxy,
or if an endpoint is a proxy's scrape port, 8080.

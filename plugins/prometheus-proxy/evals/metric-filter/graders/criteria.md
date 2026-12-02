---
type: llm
focus: {source: file, path: agent.conf}
---

The file is a Prometheus Proxy agent's config file (HOCON). The agent scrapes
`http://ledger.internal:2112/metrics`, sends the results to the proxy at `gw.example.com`, and should drop
every `go_` and `process_` metric family before it sends a scrape to the proxy, keeping the rest.

PASS if all of these hold:
- `agent.pathConfigs` has an entry scraping `http://ledger.internal:2112/metrics` at a path of one segment
  with no `/` inside it.
- If the file names the proxy, it's `gw.example.com`, in `agent.proxy.hostname` or `agent.proxy.endpoints`,
  with port 50051 or no port.
- `agent.filters`, a list beside `pathConfigs` rather than inside an entry of it, has an entry whose `path`
  is that entry's path, with both `metricNameAllow` and `metricNameDeny` present.
- `metricNameAllow` keeps every family the deny list doesn't drop: it's empty, `[]`, or holds only a regex
  that matches every name, such as `".*"`.
- `metricNameDeny` holds regexes that match whole metric names, such as `"go_.*"` and `"process_.*"`: the
  agent anchors each at both ends, so a bare prefix such as `"go_"`, or a glob such as `"go_*"`, matches no
  family.

FAIL if any of them doesn't hold, or if it drops the metrics with Prometheus's `metric_relabel_configs`
instead, after they've crossed the link.

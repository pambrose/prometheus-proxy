---
type: llm
focus: {source: file, path: prometheus.yml}
---

The file is a Prometheus config that scrapes an API's metrics through a high-availability pair of
Prometheus Proxy proxies, `gw-a.example.com` and `gw-b.example.com`, only one of which has the API's agent
connected at a time.

PASS if all of these hold:
- Both proxies are scraped at their scrape port, `gw-a.example.com:8080` and `gw-b.example.com:8080`,
  listed in `static_configs`, in one job or one job each.
- The metrics path is the agent's path with exactly one leading slash, such as `/api_metrics`, set by
  `metrics_path` or by the `__metrics_path__` label, in a target's `labels` or by relabeling.
- It uses no `http_sd_configs`: a standby proxy's empty discovery list would have Prometheus drop the
  targets.
- No target is a proxy's agent port, 50051, or the API itself.

FAIL if any of them doesn't hold.

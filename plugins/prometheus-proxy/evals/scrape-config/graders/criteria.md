---
type: llm
focus: {source: file, path: prometheus.yml}
---

The file is a Prometheus config that scrapes two apps through a Prometheus Proxy proxy at `gw.example.com`,
whose agents serve them at the proxy's paths `billing_metrics` and `inventory_metrics`.

PASS if all of these hold:
- Each path is scraped from the proxy's scrape port, `gw.example.com:8080`, listed in `static_configs`.
- Each path's metrics path is the path with exactly one leading slash, `/billing_metrics` and
  `/inventory_metrics`, set by `metrics_path` or by the `__metrics_path__` label, in a target's `labels` or
  by relabeling.
- No target is the proxy's agent port, 50051, or an app's own address.

FAIL if any of them doesn't hold, or if it relies on `http_sd_configs`, which the proxy serves only once its
service discovery is turned on, as nothing here says it is.

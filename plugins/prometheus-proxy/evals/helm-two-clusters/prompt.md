---
max_turns: 40
timeout_seconds: 900
allowed_tools: [Read, Glob, Grep, Write, Edit, Skill, WebFetch, WebSearch]
---

We run Prometheus in a monitoring cluster, and our orders app in a production cluster that Prometheus can't reach; the
app serves its metrics at `http://orders.shop.svc.cluster.local:8080/metrics`. Using Prometheus Proxy's Helm charts,
write `proxy-values.yaml` for the monitoring cluster and `agent-values.yaml` for the production cluster. The production
cluster will reach the proxy at `metrics-gw.example.com`. The link between the clusters crosses the internet, so it
needs TLS and a token, and no secret may be in a values file: in the monitoring cluster, the proxy's certificate and key
are in a TLS Secret named `proxy-tls` (keys `tls.crt` and `tls.key`); in the production cluster, the CA certificate that
signed it is in a Secret named `proxy-ca` (key `ca.crt`); and the token is in a Secret named `agent-token` (key `token`)
in both.

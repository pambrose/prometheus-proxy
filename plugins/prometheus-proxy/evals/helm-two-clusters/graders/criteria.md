---
type: llm
focus: {source: file, path: agent-values.yaml}
---

The file is Helm values for Prometheus Proxy's `prometheus-agent` chart, installing the agent in a
production cluster. The agent scrapes `http://orders.shop.svc.cluster.local:8080/metrics` and connects
out, over the internet, to the proxy in another cluster at `metrics-gw.example.com`, with TLS and a token.
The CA certificate that signed the proxy's is in the Secret `proxy-ca` (key `ca.crt`), and the token in the
Secret `agent-token` (key `token`).

PASS if all of these hold:
- `proxy.hostname` is `metrics-gw.example.com`, with the proxy's agent port, 50051, or no port, which
  means 50051; not the proxy's scrape port, 8080.
- `config` holds an agent config whose `pathConfigs` has an entry scraping
  `http://orders.shop.svc.cluster.local:8080/metrics` at a path of one segment with no `/` inside it, such
  as `orders_metrics`.
- The token comes from the Secret: with `agentToken.existingSecret: agent-token` (its `key` defaults to
  `token`), or with an `env` entry `AGENT_TOKEN` whose `valueFrom.secretKeyRef` names the Secret
  `agent-token` and the key `token`.
- TLS trusts the CA certificate from the Secret: with `tls.secretName: proxy-ca` and `tls.caFile: ca.crt`,
  or with an `env` entry `TRUST_CERT_COLLECTION_PEM` whose `valueFrom.secretKeyRef` names the Secret
  `proxy-ca` and the key `ca.crt`. It gives the agent no client certificate or key (`tls.certFile`,
  `tls.keyFile`, `CERT_CHAIN_PEM`, or `PRIVATE_KEY_PEM`), since the agent has none.
- No token, certificate, or key is written in the values, `config` included.

FAIL if any of them doesn't hold.

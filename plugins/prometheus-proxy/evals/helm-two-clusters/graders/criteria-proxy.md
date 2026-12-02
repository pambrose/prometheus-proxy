---
type: llm
focus: {source: file, path: proxy-values.yaml}
---

The file is Helm values for Prometheus Proxy's `prometheus-proxy` chart, installing the proxy in a
monitoring cluster beside Prometheus. An agent in another cluster connects to it over the internet with TLS
and a token. The proxy's certificate and key are in the TLS Secret `proxy-tls` (keys `tls.crt` and
`tls.key`), and the token in the Secret `agent-token` (key `token`).

PASS if all of these hold:
- It exposes the proxy's agent (gRPC) port to the other cluster with `agentService.enabled: true`.
- The token comes from the Secret: with `agentToken.existingSecret: agent-token` (its `key` defaults to
  `token`), or with an `env` entry `AGENT_TOKEN` whose `valueFrom.secretKeyRef` names the Secret
  `agent-token` and the key `token`.
- TLS comes from the Secret: with `tls.secretName: proxy-tls`, `tls.certFile: tls.crt`, and
  `tls.keyFile: tls.key`, or with `env` entries `CERT_CHAIN_PEM` and `PRIVATE_KEY_PEM` whose
  `valueFrom.secretKeyRef` names the Secret `proxy-tls` and the keys `tls.crt` and `tls.key`.
- It sets neither `tls.caFile` nor `TRUST_CERT_COLLECTION_PEM`, which would have the proxy require a
  client certificate the agent doesn't have.
- No token, certificate, or key is written in the values.

FAIL if any of them doesn't hold, or if it makes the proxy's main Service a `LoadBalancer`
(`service.type`), which would put the unauthenticated scrape port on the internet.

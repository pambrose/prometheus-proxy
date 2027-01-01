# Prometheus Proxy's Go Agent

Serve a Go program's metrics through a [Prometheus Proxy](https://github.com/pambrose/prometheus-proxy), so Prometheus
can scrape a program it can't reach, such as one behind a firewall. The program needs no metrics port: the agent connects
out to the proxy, and answers the scrapes the proxy sends back with a handler called in the program.

```bash
go get github.com/pambrose/prometheus-proxy/go/agent
```

```go
a, err := agent.New(agent.Config{
	Name:    "orders",
	Proxies: []string{"proxy.example.com:50051"},
	Paths:   []agent.Path{{Path: "orders_metrics", Handler: promhttp.Handler()}},
})
if err != nil {
	log.Fatal(err)
}
go a.Run(ctx)
```

Prometheus then scrapes `/orders_metrics` on the proxy. [`examples/orders`](examples/orders/main.go) is a whole program,
and the docs site's [Go Agent](https://prometheus-proxy.com/go-agent/) page has every setting.

- **A handler is any `http.Handler`**, so the agent works with any metrics library, and depends only on gRPC and
  protobuf.
- **`Run` never gives up.** It reconnects until its context is done, and moves through `Proxies` in order when it can't
  register with one. `Connected` and `ProxyEndpoint` are for a health check.
- **The last agent of an identity to register a path takes it over,** as a deploy's new version should. The one that had
  it logs who took it, and takes it back once no agent serves it. An agent's identity comes from its token, and one of
  another identity is refused the path while it's served. Set `Consolidated` in agents meant to share a path.
- **It leaves the program alone.** A handler that panics fails only its scrape, and one that outlasts its scrape isn't
  called again until it returns.
- **Native histograms** reach Prometheus when its job has `scrape_native_histograms`.
- **It works with a proxy behind nginx**, whose transport filter is off, with no setting for it: the agent finds out as it
  connects.
- **It goes through an HTTP proxy** when `HTTPS_PROXY` names one and `NO_PROXY` doesn't leave the proxy out.
- **`ConfigFromEnv`** reads the proxy, the token, and a certificate to trust from the variables the JVM agent's
  `fromEnvironment()` does.

This module is v0, so its API may still change. It has what a program needs to serve its metrics, and not the JVM agent's
other features: it doesn't scrape URLs, filter metrics, discover targets, or show its dashboard on the proxy's screens
page.

## Development

From the repository's root:

```bash
make go-check         # gofmt, vet, the tests with the race detector, and that the protobuf messages are current
make go-conformance   # The agent conformance suite, with this agent against the checkout's proxy (needs a JDK)
make go-proto         # Regenerate the protobuf messages after a change to the proxy's proto
```

[`docs/AGENT_PROTOCOL.md`](../docs/AGENT_PROTOCOL.md) is what an agent has to do, in any language.

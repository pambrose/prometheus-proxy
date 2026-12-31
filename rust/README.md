# Prometheus Proxy's Rust Agent

Serve a Rust program's metrics through a [Prometheus Proxy](https://github.com/pambrose/prometheus-proxy), so Prometheus
can scrape a program it can't reach, such as one behind a firewall. The program needs no metrics port: the agent connects
out to the proxy, and answers the scrapes the proxy sends back with a closure called in-process.

```toml
[dependencies]
prometheus-client = "0.26"
prometheus-proxy-agent = { version = "0.1", features = ["prometheus-client"] }
tokio = { version = "1", features = ["macros", "rt-multi-thread"] }
```

```rust,no_run
use prometheus_client::{metrics::counter::Counter, registry::Registry};
use prometheus_proxy_agent::{Agent, Path};

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut registry = Registry::default();
    let orders: Counter = Counter::default();
    registry.register("orders", "The orders taken", orders.clone());

    let agent = Agent::builder()
        .name("orders")
        .proxy("proxy.example.com:50051")
        .path(Path::registry("orders_metrics", registry))
        .build()?;
    tokio::spawn(agent.run(std::future::pending::<()>()));

    // The program's work
    orders.inc();
    Ok(())
}
```

Prometheus then scrapes `/orders_metrics` on the proxy. The
[Rust Agent](https://prometheus-proxy.com/rust-agent/) page of the proxy's docs has every setting, and what to do when
something fails, and
[`examples/orders.rs`](https://github.com/pambrose/prometheus-proxy/blob/master/rust/examples/orders.rs) is a whole
program to run.

Any other metrics library works too, with no feature: give the path a closure that returns the metrics as text.

```rust
use prometheus_proxy_agent::{Agent, Metrics, Path};

let agent = Agent::builder()
    .proxy("proxy.example.com:50051")
    .path(Path::new("orders_metrics", |_| Ok(Metrics::text("orders_total 3\n"))))
    .build()?;
# Ok::<(), prometheus_proxy_agent::Error>(())
```

- **`run` never gives up.** It reconnects until the future it's given completes, and moves through the proxies in order
  when it can't register with one. `Agent::status` gives a handle for a health check.
- **The last agent of an identity to register a path takes it over,** as a deploy's new version should. The one that had
  it logs who took it, and takes it back once no agent serves it. An agent's identity comes from its token, and one of
  another identity is refused the path while it's served. Set `consolidated` in agents meant to share a path.
- **It leaves the program alone.** Each scrape runs on a thread of its own, so a closure may block. One that panics fails
  only its scrape, unless the program is built with `panic = "abort"`, and one that outlasts its scrape isn't called again
  until it returns.
- **Its TLS is rustls, on aws-lc-rs,** as rustls is by default. In a program on ring, as `kube`'s defaults are, add the
  agent with `default-features = false` and its `ring` feature. With both on, rustls panics where the program makes a
  TLS configuration, unless it has called `CryptoProvider::install_default` to choose one.
- **Native histograms** reach Prometheus when its job has `scrape_native_histograms`.
- **It works with a proxy behind nginx**, whose transport filter is off, with no setting for it: the agent finds out as it
  connects.
- **It goes through an HTTP proxy** when `HTTPS_PROXY` names one and `NO_PROXY` doesn't leave the proxy out.
- **`Agent::from_env`** reads the proxy, the token, and a certificate to trust from the variables the JVM agent's
  `fromEnvironment()` does. `client_certificate` adds the agent's, for a proxy that asks for one.
- **It logs through [`tracing`](https://docs.rs/tracing)**, so a program sees why the agent can't connect only if it has
  a subscriber.

The crate is 0.x, so its API may still change. It has what a program needs to serve its metrics, and not the JVM agent's
other features: it doesn't scrape URLs, filter metrics, discover targets, or show its dashboard on the proxy's screens
page.

## Development

From the repository's root:

```bash
make rust-check         # rustfmt, clippy, the tests and docs, and that the protobuf messages are current
make rust-conformance   # The agent conformance suite, with this agent against the checkout's proxy (needs a JDK)
make rust-proto         # Regenerate the protobuf messages after a change to the proxy's proto
```

[`docs/AGENT_PROTOCOL.md`](https://github.com/pambrose/prometheus-proxy/blob/master/docs/AGENT_PROTOCOL.md) is what an
agent has to do, in any language.

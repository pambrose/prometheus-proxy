# The Rust Agent

A Rust program runs the agent in-process: it connects out to the proxy, and answers each scrape by calling a closure
that gives the program's metrics, so the program opens no port. It's a smaller agent than the JVM's, with settings in
code alone: no config file, HOCON key, or option applies to it. The page is
[Rust Agent](https://prometheus-proxy.com/rust-agent/).

Add the crate to `Cargo.toml`:

<!-- snippet: RustAgent.txt:dependencies -->
```toml
[dependencies]
prometheus-client = "0.26"
prometheus-proxy-agent = { version = "0.1", features = ["prometheus-client"] }
tokio = { version = "1", features = ["macros", "rt-multi-thread"] }
tracing-subscriber = "0.3"
```

- **Keep `prometheus-client` at that version** to serve its `Registry`: another version's isn't the type the crate takes.
  Leave out the crate and the feature for another metrics library.
- **In a program on ring,** as `kube`'s defaults are, add the agent with `default-features = false` and `"ring"` among
  its features. Its TLS is rustls on aws-lc-rs, rustls's default. With both on, rustls panics where the program makes a
  TLS configuration (`Could not automatically determine the process-level CryptoProvider`), unless the program has
  chosen one with `CryptoProvider::install_default`.
- **Keep a `tracing` subscriber,** without which the agent's log lines go nowhere.
- **The agent needs Rust 1.88 or later.** The crate is 0.x, versioned apart from the proxy, and works with released
  proxies.

## A Program with No HTTP Server

<!-- snippet: rust/examples/docs/worker.rs:worker -->
```rust
use std::error::Error;

use prometheus_client::{metrics::counter::Counter, registry::Registry};
use prometheus_proxy_agent::{Agent, Path};

/// A worker with no HTTP server: for each scrape, the agent reads the registry
/// in the program.
#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    // Shows the agent's log lines, which it writes with tracing
    tracing_subscriber::fmt::init();

    let mut registry = Registry::default();
    let jobs: Counter = Counter::default();
    registry.register("jobs", "The jobs done", jobs.clone());

    // The proxy, from PROMETHEUS_PROXY, and how to reach it
    let agent = Agent::from_env()?
        .name("worker")
        .path(Path::registry("worker_metrics", registry))
        .build()?;
    // Until the program ends
    tokio::spawn(agent.run(std::future::pending::<()>()));

    work(&jobs).await;
    Ok(())
}
```

`build` refuses settings with no proxy. For a program that also runs where there's none, as on a developer's machine,
which needs `tracing = "0.1"` too:

<!-- snippet: rust/examples/docs/optional.rs:optional -->
```rust
use prometheus_proxy_agent::Builder;
use tracing::{error, info};

/// Runs the agent until the program ends, where there's a proxy and the
/// settings work. The program goes on either way.
fn start_agent(settings: Builder) {
    if !settings.names_proxy() {
        info!("No proxy is set, so the Prometheus agent stays off");
        return;
    }
    match settings.build() {
        Ok(agent) => {
            tokio::spawn(agent.run(std::future::pending::<()>()));
        }
        Err(error) => error!(%error, "The Prometheus agent stays off"),
    }
}
```

- **`run` takes the agent, and lasts until the future it's given completes,** reconnecting every 3 seconds for as long
  as it takes. It returns nothing. For a health check to show whether the agent is connected, take `agent.status()`
  before it, and call its `is_connected()`. Don't fail a liveness check on it: a restart doesn't bring back the proxy.
- **A closure or a library that panics, fails, or hangs** fails only its scrape, unless the program is built with
  `panic = "abort"`. Each call is on a thread of its own, so it may block.

To have the agent leave the proxy before the program ends, once the last job's metrics can have been scraped:

<!-- snippet: rust/examples/docs/stop.rs:stop -->
```rust
// Completes once `stop` is dropped, or sent a value
let (stop, stopped) = tokio::sync::oneshot::channel::<()>();
let running = tokio::spawn(agent.run(stopped));

work().await;

drop(stop);
running.await?; // Until the agent has left the proxy
```

## Other Metrics Libraries

Without the feature, `Path::new` takes a closure that returns the metrics as text. The `prometheus` crate:

<!-- snippet: rust/examples/docs/prometheus_crate.rs:prometheus -->
```rust
use prometheus::TextEncoder;
use prometheus_proxy_agent::{Metrics, Path};

/// Serves the prometheus crate's default registry.
fn worker_metrics() -> Path {
    Path::new("worker_metrics", |_| {
        let families = prometheus::gather();
        Ok(Metrics::text(TextEncoder::new().encode_to_string(&families)?))
    })
}
```

The `metrics` crate, with `metrics-exporter-prometheus` and `default-features = false`:

<!-- snippet: rust/examples/docs/metrics_crate.rs:metrics -->
```rust
use std::time::Duration;

use metrics_exporter_prometheus::{BuildError, PrometheusBuilder};
use prometheus_proxy_agent::{Metrics, Path};
use tokio::time::sleep;

/// Serves what the program records with the metrics crate's macros.
fn worker_metrics() -> Result<Path, BuildError> {
    let recorder = PrometheusBuilder::new().install_recorder()?;
    // Keeps the histograms from growing while no scrape comes to read them
    let upkeep = recorder.clone();
    tokio::spawn(async move {
        loop {
            sleep(Duration::from_secs(5)).await;
            upkeep.run_upkeep();
        }
    });
    Ok(Path::new("worker_metrics", move |_| Ok(Metrics::text(recorder.render()))))
}
```

## A Program without tokio

Give the agent a runtime on a thread of its own, with `tokio`'s `rt` feature:

<!-- snippet: rust/examples/docs/thread.rs:thread -->
```rust
use std::{io, thread};

use prometheus_proxy_agent::Agent;
use tokio::runtime;

/// Runs the agent on a thread of its own until the program ends, for a program
/// that doesn't use tokio.
fn run_on_thread(agent: Agent) -> io::Result<()> {
    let runtime = runtime::Builder::new_current_thread().enable_all().build()?;
    let run = move || runtime.block_on(agent.run(std::future::pending::<()>()));
    thread::Builder::new().name("prometheus-agent".to_owned()).spawn(run)?;
    Ok(())
}
```

## Settings

The builder's methods, from `Agent::builder()` or `Agent::from_env()`. A `proxy` and a `path` are required:

| Method                   | Default                 | What it sets                                                                                                                      |
|:-------------------------|:------------------------|:----------------------------------------------------------------------------------------------------------------------------------|
| `name`                   | `Unnamed-` and the host | The agent's name on the proxy's dashboard                                                                                         |
| `proxy`                  |                         | A proxy's agent port, `host:port`, or `host` for port 50051. Call it for each, in order of preference for failover                |
| `path`                   |                         | A `Path` (one segment), from `Path::registry` or `Path::new`. Call it for each. `.label(name, value)` is for the proxy's service discovery |
| `token`                  |                         | The agent's token                                                                                                                 |
| `tls`                    | None, plaintext         | A `Tls`                                                                                                                           |
| `client_certificate`     |                         | The agent's certificate and its key, in PEM, for mutual TLS, added to the TLS set so far                                          |
| `consolidated`           | `false`                 | Whether other agents that set it too can serve the same paths                                                                     |
| `scrape_timeout`         | 15 seconds              | The longest a scrape may take, a `Duration`                                                                                       |
| `max_concurrent_scrapes` | 4                       | How many scrapes run at once                                                                                                      |

`Agent::from_env` sets three of them from the environment, and nothing for a variable that is unset or blank:

- `PROMETHEUS_PROXY` adds a `proxy` for each address, separated by commas.
- `PROMETHEUS_AGENT_TOKEN` sets `token`.
- `PROMETHEUS_PROXY_CERT`, the CA's certificate as PEM or its base64, sets `tls`.
- `PROMETHEUS_PROXY_AUTHORITY` is the name to check the proxy's certificate for, read only with the certificate.
  **Unset, it's `prometheus-proxy`, not the host the agent dials.** For a certificate issued to the proxy's host name,
  set it to that name.

For a proxy whose certificate a public CA issued, call `.tls(Tls::new())`.

## Replicas

The last agent of an identity to register a path takes it over. The one that had it waits, and takes it back once no
agent serves it. An agent whose token is another identity's (`proxy.auth`) is refused the path while it's served. So
only one of several replicas is scraped at a path they share. Give each replica a path of its own, such as one with its
host name in it, and have Prometheus find the paths with `http_sd_configs` from the proxy's service discovery
([standalone.md](standalone.md) has both sides' settings). Or set `consolidated` in all of them, and give each one's
series a label that tells them apart, since the proxy joins their answers into one scrape.

At a path two of them serve in turn, as in a deploy, the metrics need that label too: without it, Prometheus counts
events twice when the path goes back to the first.

## What It Leaves Out

Scraping a URL, metric filters, target discovery, a dashboard, the `agent_*` metrics, and tracing. Run a standalone
agent beside the program for any of those ([standalone.md](standalone.md)).

## Check It Works

The program's log says `The agent is connected proxy="localhost:50051"`, then how many paths it serves, and
`curl -i http://localhost:8080/worker_metrics` on the proxy answers 200. With no line at all, the program has no
`tracing` subscriber, or `tracing-subscriber`'s `env-filter` feature is on, which shows only errors until
`RUST_LOG=info` is set. Otherwise:

| The log line                                              | What to do                                                                                                                                                    |
|:----------------------------------------------------------|:--------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `The agent isn't connected to its proxy, and tries again` | Read its `error`: `Connection refused` or a timeout is the address or a firewall, `no answer in` something that takes the connection and says nothing, such as a load balancer with no proxy behind it, `through the HTTP proxy` the one `HTTPS_PROXY` names, `Unauthenticated` the token, `invalid peer certificate` the certificate or the name it's checked for, and `connection error` most often a proxy that expects TLS |
| `The proxy refused a path`                                | Its `reason` says why, and `retried` whether the agent tries again by itself                                                                                  |
| `Another agent took a path, which this one takes back once it's free` | Its `by` names the agent. Expect it in a deploy, and see [Replicas](#replicas) |
| `A scrape failed`                                         | Its `status`, `reason`, and `cause` say what became of the closure                                                                                            |

The same failure within 10 minutes is logged at DEBUG, but for a failed scrape and a path another agent took, which are
always a WARN.

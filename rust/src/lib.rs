//! Serves a Rust program's metrics through a [Prometheus Proxy](https://prometheus-proxy.com), so Prometheus can scrape a
//! program it can't reach, such as one behind a firewall. The program needs no metrics port: the agent connects out to the
//! proxy, and answers the scrapes the proxy sends back with a closure called in-process.
//!
//! ```no_run
//! use prometheus_proxy_agent::{Agent, Metrics, Path};
//!
//! # async fn serve() -> Result<(), prometheus_proxy_agent::Error> {
//! let agent = Agent::builder()
//!     .name("orders")
//!     .proxy("proxy.example.com:50051")
//!     .path(Path::new("orders_metrics", |_| Ok(Metrics::text("orders_total 3\n"))).label("team", "orders"))
//!     .build()?;
//! let status = agent.status(); // For a health check
//! tokio::spawn(agent.run(std::future::pending::<()>()));
//! # Ok(())
//! # }
//! ```
//!
//! With the `prometheus-client` feature, `Path::registry` serves a
//! [`prometheus-client`](https://docs.rs/prometheus-client) registry, native histograms included.
//!
//! The agent needs a tokio runtime, with its I/O and time enabled. It logs through [`tracing`], so a program sees why an
//! agent can't connect only if it has a subscriber.

mod agent;
mod config;
mod connection;
mod dial;
mod log;
mod paths;
mod pb;
#[cfg(feature = "prometheus-client")]
mod registry;
mod result;
mod scrape;
mod tls;

#[cfg(test)]
mod tests;

pub use agent::{Agent, Status};
pub use config::{Builder, Error, Path};
pub use scrape::{Metrics, Scrape, SourceError};
pub use tls::Tls;

/// The README, whose examples are tested as the documentation's are.
#[cfg(all(doctest, feature = "prometheus-client"))]
#[doc = include_str!("../README.md")]
struct Readme;

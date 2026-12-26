//! A program with no HTTP server, whose metrics Prometheus scrapes through a Prometheus Proxy. It takes the proxy from
//! `PROMETHEUS_PROXY`, and the rest of what `Agent::from_env` reads:
//!
//! ```bash
//! PROMETHEUS_PROXY=localhost:50051 cargo run --example orders --features prometheus-client
//! ```
//!
//! Prometheus then scrapes `/orders_metrics` on the proxy.

use std::{error::Error, time::Duration};

use prometheus_client::{
    metrics::{
        counter::Counter,
        histogram::{Histogram, NativeHistogramConfig},
    },
    registry::Registry,
};
use prometheus_proxy_agent::{Agent, Path};
use tokio::{signal, sync::oneshot, time::sleep};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    // Without it, the agent's log lines go nowhere
    tracing_subscriber::fmt::init();

    let mut registry = Registry::default();
    let orders: Counter = Counter::default();
    registry.register("orders", "The orders filled", orders.clone());
    // A native histogram, which Prometheus reads only in protobuf: the agent serves whichever format a scrape asks for
    let duration = Histogram::new_native(NativeHistogramConfig::default());
    registry.register("order_duration_seconds", "How long an order took to fill", duration.clone());

    let agent = Agent::from_env()?.name("orders").path(Path::registry("orders_metrics", registry)).build()?;
    let (stop, stopped) = oneshot::channel::<()>();
    let running = tokio::spawn(agent.run(stopped));

    tokio::select! {
        () = fill_orders(&orders, &duration) => {}
        interrupted = signal::ctrl_c() => interrupted?,
    }

    // So the proxy sees the agent leave, rather than a connection that drops
    drop(stop);
    running.await?;
    Ok(())
}

async fn fill_orders(orders: &Counter, duration: &Histogram) {
    loop {
        let took = Duration::from_millis(50 + orders.get() * 37 % 200);
        sleep(took).await;
        orders.inc();
        duration.observe(took.as_secs_f64());
    }
}

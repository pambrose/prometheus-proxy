// --8<-- [start:prometheus]
use prometheus::TextEncoder;
use prometheus_proxy_agent::{Metrics, Path};

/// Serves the prometheus crate's default registry.
fn worker_metrics() -> Path {
    Path::new("worker_metrics", |_| {
        let families = prometheus::gather();
        Ok(Metrics::text(TextEncoder::new().encode_to_string(&families)?))
    })
}
// --8<-- [end:prometheus]

#[cfg(test)]
#[test]
fn the_path_is_one_an_agent_serves() {
    crate::testing::settings().path(worker_metrics()).build().unwrap();
}

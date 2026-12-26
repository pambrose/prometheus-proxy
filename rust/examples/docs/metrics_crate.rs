// --8<-- [start:metrics]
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
// --8<-- [end:metrics]

#[cfg(test)]
#[tokio::test]
async fn the_path_is_one_an_agent_serves() {
    crate::testing::settings().path(worker_metrics().unwrap()).build().unwrap();
}

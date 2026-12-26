//! Serves a `prometheus-client` registry at a path.

use std::sync::Arc;

use prometheus_client::{
    encoding::{prometheus_protobuf, prometheus_text, text},
    registry::Registry,
};

use crate::{
    Metrics, Path, Scrape, SourceError,
    scrape::{Format, preferred_format},
};

const PROTOBUF: &str = "application/vnd.google.protobuf; proto=io.prometheus.client.MetricFamily; encoding=delimited";
const OPEN_METRICS: &str = "application/openmetrics-text; version=1.0.0; charset=utf-8";

impl Path {
    /// A path answered by the metrics of a `prometheus-client` registry. Needs the crate's `prometheus-client` feature.
    ///
    /// Each scrape gets the format Prometheus prefers of protobuf, OpenMetrics, and Prometheus's text. A histogram's native
    /// buckets go only in protobuf, which Prometheus asks for in a job with `scrape_native_histograms`: a scrape in text
    /// gets the count and sum of one that has no others. A scrape gets every metric, even one whose query names some with
    /// `name[]`. [Consolidated](crate::Builder::consolidated) agents answer in Prometheus's text alone.
    ///
    /// The registry is one of `prometheus-client` 0.26.
    pub fn registry(path: impl Into<String>, registry: impl Into<Arc<Registry>>) -> Self {
        let registry = registry.into();
        Self::new(path, move |scrape| encoded(&registry, scrape))
    }
}

fn encoded(registry: &Registry, scrape: &Scrape) -> Result<Metrics, SourceError> {
    match preferred_format(scrape.accept()) {
        Format::Protobuf => Ok(Metrics::new(PROTOBUF, prometheus_protobuf::encode_to_vec(registry)?)),
        // The proxy joins the answers of agents that share a path if they're in one format, so this one's can't depend on
        // whether it has recorded a native histogram yet
        Format::OpenMetrics if !scrape.is_shared => {
            let mut body = String::new();
            match text::encode(&mut body, registry) {
                Ok(()) => Ok(Metrics::new(OPEN_METRICS, body)),
                // Which it can't have for a histogram with only native buckets, and the older text format can
                Err(_) => plain_text(registry),
            }
        }
        Format::OpenMetrics | Format::Text => plain_text(registry),
    }
}

fn plain_text(registry: &Registry) -> Result<Metrics, SourceError> {
    let mut body = String::new();
    prometheus_text::encode(&mut body, registry)?;
    Ok(Metrics::text(body))
}

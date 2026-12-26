use prometheus_client::{
    metrics::{
        counter::Counter,
        histogram::{Histogram, NativeHistogramConfig},
    },
    registry::Registry,
};

use super::{
    Agent, Path,
    result::body_of,
    scrape::{answer, scrape_of},
};
use crate::{
    Builder,
    pb::{ScrapeRequest, ScrapeResponse},
    scrape::is_protobuf,
};

const PROTOBUF: &str = "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited";
const OPEN_METRICS: &str = "application/openmetrics-text;version=1.0.0;q=0.5";
const TEXT: &str = "text/plain;version=0.0.4;q=0.3";
const SERVED_OPEN_METRICS: &str = "application/openmetrics-text; version=1.0.0; charset=utf-8";
const SERVED_TEXT: &str = "text/plain; version=0.0.4; charset=utf-8";

/// What a scrape that names these formats, of a proxy that carries protobuf, gets from an agent that serves `registry`.
async fn scrape(registry: Registry, accept: &str) -> ScrapeResponse {
    scrape_as(Agent::builder(), registry, accept).await
}

async fn scrape_as(settings: Builder, registry: Registry, accept: &str) -> ScrapeResponse {
    let agent = settings.proxy("localhost").path(Path::registry("metrics", registry)).build().unwrap();
    let request = ScrapeRequest { accept: accept.to_owned(), protobuf: true, ..scrape_of("metrics") };
    answer(&agent, &request).await
}

async fn text_of(registry: Registry, accept: &str) -> (String, String) {
    let answer = scrape(registry, accept).await;
    assert_eq!(answer.status_code, 200, "{}", answer.failure_reason);
    (answer.content_type.clone(), String::from_utf8(body_of(&answer)).unwrap())
}

async fn plain_text_of(registry: Registry, accept: &str) -> String {
    let (content_type, body) = text_of(registry, accept).await;
    assert_eq!(content_type, SERVED_TEXT);
    body
}

fn counting() -> Registry {
    let (mut registry, orders) = (Registry::default(), Counter::<u64>::default());
    registry.register("orders", "The orders taken", orders.clone());
    orders.inc_by(3);
    registry
}

/// A registry whose histogram has only native buckets, which OpenMetrics' text has no form for.
fn native() -> Registry {
    let mut registry = Registry::default();
    let latency = Histogram::new_native(NativeHistogramConfig::default());
    registry.register("latency_seconds", "How long an order takes", latency.clone());
    latency.observe(0.25);
    registry
}

#[tokio::test]
async fn a_registry_is_served_in_the_format_prometheus_prefers() {
    let (content_type, body) = text_of(counting(), &format!("{OPEN_METRICS},{TEXT}")).await;
    assert_eq!(content_type, SERVED_OPEN_METRICS);
    assert!(body.contains("\norders_total 3\n") && body.ends_with("# EOF\n"), "{body}");

    for accept in [TEXT, "", "*/*"] {
        let body = plain_text_of(counting(), accept).await;
        assert!(body.ends_with("\norders_total 3\n"), "{body}");
    }

    let answer = scrape(counting(), &format!("{PROTOBUF},{OPEN_METRICS},{TEXT}")).await;
    assert_eq!(answer.content_type, PROTOBUF.replace(';', "; "));
    assert!(is_protobuf(&answer.content_type) && body_of(&answer).windows(12).any(|bytes| bytes == b"orders_total"));
}

#[tokio::test]
async fn a_native_histogram_is_served_in_every_format() {
    let answer = scrape(native(), PROTOBUF).await;
    assert!(is_protobuf(&answer.content_type));
    // Its count and sum, which are all that text can say of it, in place of a scrape that fails
    for accept in [TEXT, OPEN_METRICS] {
        let body = plain_text_of(native(), accept).await;
        assert!(
            body.contains("\nlatency_seconds_count 1\n") && body.contains("\nlatency_seconds_sum 0.25\n"),
            "{body}"
        );
    }
}

// The proxy joins only answers in one format, and drops the others, so an agent's can't depend on what it has recorded
#[tokio::test]
async fn agents_that_share_a_path_answer_in_one_format() {
    for registry in [counting(), native()] {
        let settings = Agent::builder().consolidated(true);
        let answer = scrape_as(settings, registry, &format!("{OPEN_METRICS},{TEXT}")).await;
        assert_eq!(answer.content_type, SERVED_TEXT);
    }
}

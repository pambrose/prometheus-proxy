//! What a machine sells, and the series it counts it in.

use std::{
    sync::atomic::{AtomicBool, Ordering},
    thread,
    time::{Duration, Instant},
};

use prometheus_client::{encoding::text::encode, registry::Registry};

use crate::machine::Machine;

const SALES: &str = "vending_sales_total";
const STOCK: &str = "vending_stock_items";
const CELSIUS: &str = "vending_cabinet_celsius";

/// The value of each series with this name.
fn values(metrics: &Registry, name: &str) -> Vec<f64> {
    let mut text = String::new();
    encode(&mut text, metrics).unwrap();
    text.lines()
        .filter_map(|line| line.rsplit_once(' '))
        .filter(|(series, _)| series.split('{').next() == Some(name))
        .map(|(_, value)| value.parse().unwrap())
        .collect()
}

#[test]
fn only_a_site_with_a_machine_opens() {
    for site in ["gym", "office", "station"] {
        assert!(Machine::new(site).is_ok(), "{site}");
    }
    assert_eq!(
        Machine::new("pool").err().as_deref(),
        Some(r#"SITE is "pool", not gym, office, or station"#)
    );
}

#[test]
fn each_product_has_its_series_before_its_first_sale() {
    for site in ["gym", "office", "station"] {
        let (_machine, metrics) = Machine::new(site).unwrap();
        assert_eq!(values(&metrics, SALES), [0.0, 0.0], "{site}");
        assert_eq!(values(&metrics, STOCK), [40.0, 40.0], "{site}");
    }
}

#[test]
fn a_sale_takes_an_item_from_stock() {
    let (mut machine, metrics) = Machine::new("gym").unwrap();
    machine.sell();
    assert_eq!(values(&metrics, SALES).iter().sum::<f64>(), 1.0);
    assert_eq!(values(&metrics, STOCK).iter().sum::<f64>(), 79.0);
}

#[test]
fn a_product_that_sells_out_is_refilled() {
    let (mut machine, metrics) = Machine::new("gym").unwrap();
    for _ in 0..500 {
        machine.sell();
        for stock in values(&metrics, STOCK) {
            assert!((0.0..=40.0).contains(&stock), "{stock}");
        }
    }
    assert_eq!(values(&metrics, SALES).iter().sum::<f64>(), 500.0);
}

#[test]
fn the_cabinet_stays_cold() {
    let (mut machine, metrics) = Machine::new("gym").unwrap();
    let mut seen = values(&metrics, CELSIUS);
    for _ in 0..500 {
        machine.sell();
        seen.extend(values(&metrics, CELSIUS));
    }
    assert_eq!(seen.len(), 501);
    assert!(seen.iter().all(|celsius| (2.0..=6.0).contains(celsius)), "{seen:?}");
    assert!(seen.iter().any(|celsius| *celsius != seen[0]), "it never moved");
}

#[test]
fn a_closing_machine_stops_selling() {
    let (mut machine, _metrics) = Machine::new("gym").unwrap();
    let closing = AtomicBool::new(false);
    let start = Instant::now();
    thread::scope(|scope| {
        scope.spawn(|| machine.open(&closing));
        thread::sleep(Duration::from_millis(100));
        closing.store(true, Ordering::Relaxed);
    });
    assert!(start.elapsed() < Duration::from_secs(3), "{:?}", start.elapsed());
}

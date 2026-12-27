//! The machine, which sells its site's two products to a customer every second or two.

use std::{
    sync::atomic::{AtomicBool, AtomicU64, Ordering},
    thread,
    time::{Duration, Instant},
};

use prometheus_client::{
    metrics::{counter::Counter, family::Family, gauge::Gauge},
    registry::Registry,
};
use tracing::info;

/// How many of a product a full slot holds.
const FULL: i64 = 40;
/// The temperature the cabinet returns to, in degrees Celsius.
const CHILLED: f64 = 4.0;
/// The longest the machine goes without looking whether it's to close.
const NAP: Duration = Duration::from_millis(200);

/// A vending machine, and the metrics it keeps of its sales.
pub struct Machine {
    slots: Vec<Slot>,
    celsius: Gauge<f64, AtomicU64>,
}

struct Slot {
    product: &'static str,
    sales: Counter,
    stock: Gauge,
}

impl Machine {
    /// The site's machine, with its slots full, and the registry of its metrics.
    pub fn new(site: &str) -> Result<(Machine, Registry), String> {
        let products = match site {
            "gym" => ["water", "protein bar"],
            "office" => ["cola", "chocolate"],
            "station" => ["lemonade", "crisps"],
            _ => {
                return Err(format!(
                    "SITE is {site:?}, not gym, office, or station"
                ));
            }
        };

        let sales = Family::<[(&str, &str); 1], Counter>::default();
        let stock = Family::<[(&str, &str); 1], Gauge>::default();
        let celsius = Gauge::<f64, AtomicU64>::default();
        celsius.set(CHILLED);
        let mut metrics = Registry::default();
        metrics.register("vending_sales", "Items sold", sales.clone());
        metrics.register(
            "vending_stock_items",
            "Items left to sell",
            stock.clone(),
        );
        metrics.register(
            "vending_cabinet_celsius",
            "The cabinet's temperature",
            celsius.clone(),
        );

        // Asking a family for a product's series makes it, so each is there before its first sale
        let slots = products.map(|product| {
            let slot = Slot {
                product,
                sales: sales.get_or_create(&[("product", product)]).clone(),
                stock: stock.get_or_create(&[("product", product)]).clone(),
            };
            slot.stock.set(FULL);
            slot
        });
        Ok((Machine { slots: slots.into(), celsius }, metrics))
    }

    /// Sells to one customer after another until it's told to close.
    pub fn open(&mut self, closing: &AtomicBool) {
        info!("The machine is open");
        while next_customer(closing) {
            self.sell();
        }
        info!("The machine is closed");
    }

    /// Sells one item, of a product picked at random, which it refills first if it's sold out.
    pub fn sell(&mut self) {
        let slot = &self.slots[fastrand::usize(..self.slots.len())];
        if slot.stock.get() == 0 {
            slot.stock.set(FULL);
            info!(product = slot.product, "Refilled a slot that sold out");
        }
        slot.stock.dec();
        slot.sales.inc();

        // The flap lets a little warm air in, and the cooler works against it
        let drift = (fastrand::f64() - 0.5) * 0.4;
        self.celsius.set(self.celsius.get() * 0.9 + CHILLED * 0.1 + drift);
    }
}

/// Waits for the next customer, or returns false as soon as the machine is told to close.
fn next_customer(closing: &AtomicBool) -> bool {
    let arrives = Instant::now() + Duration::from_millis(fastrand::u64(750..=2250));
    while !closing.load(Ordering::Relaxed) {
        let left = arrives.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return true;
        }
        thread::sleep(left.min(NAP));
    }
    false
}

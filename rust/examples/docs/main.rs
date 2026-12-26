//! The code the Rust agent's docs show, so what they show compiles. The docs
//! site's Rust Agent page includes its sections. `README.md`'s examples aren't
//! here: the crate's documentation tests compile those. `orders` is the example
//! to run.

// Each section is what a program would have, and only the tests use most
#![allow(dead_code)]

mod metrics_crate;
mod optional;
mod paths;
mod prometheus_crate;
mod stop;
mod thread;
mod tls;
mod worker;

fn main() {}

/// What the examples' tests share, which check that the agent takes what each
/// gives it.
#[cfg(test)]
mod testing {
    use prometheus_proxy_agent::{Agent, Builder, Metrics, Path};

    /// A proxy that isn't there.
    pub const PROXY: &str = "localhost:1";

    /// Settings with a proxy, and no path yet.
    pub fn settings() -> Builder {
        Agent::builder().proxy(PROXY)
    }

    pub fn agent() -> Agent {
        let path = Path::new("metrics", |_| Ok(Metrics::text("up 1\n")));
        settings().path(path).build().unwrap()
    }
}

//! The crate's tests, which its package leaves out: they read the repository's files.

use crate::{Agent, Error, Metrics, Path, Scrape, SourceError, Tls};

mod agent;
mod config;
mod dial;
mod log;
mod paths;
mod proxy;
#[cfg(feature = "prometheus-client")]
mod registry;
mod result;
mod scrape;
mod tls;

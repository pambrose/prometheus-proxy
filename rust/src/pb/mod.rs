//! The messages an agent and a proxy send each other, and the calls that carry them, generated from the proxy's
//! `proxy_service.proto` by `internal/protogen`.

// The calls are named as the proto names them
#![allow(non_camel_case_types)]

use std::time::Duration;

#[rustfmt::skip]
mod proxy_service;

pub(crate) use proxy_service::*;

/// The time a message gives in milliseconds, or `None` for 0, which is how it says there's none.
pub(crate) fn duration_of(millis: i64) -> Option<Duration> {
    u64::try_from(millis).ok().filter(|millis| *millis > 0).map(Duration::from_millis)
}

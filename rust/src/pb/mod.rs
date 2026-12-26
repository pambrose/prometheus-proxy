//! The messages an agent and a proxy send each other, and the calls that carry them, generated from the proxy's
//! `proxy_service.proto` by `internal/protogen`.

// Generated code isn't held to the crate's lints, and an agent makes only some of the calls
#![allow(clippy::all, dead_code, missing_docs, non_camel_case_types, unreachable_pub)]

#[rustfmt::skip]
mod proxy_service;

pub(crate) use proxy_service::*;
